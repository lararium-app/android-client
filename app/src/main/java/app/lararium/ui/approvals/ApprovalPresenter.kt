package app.lararium.ui.approvals

import app.lararium.hearth.watch.CardInfo
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One labelled line of an approval's details ("Message  hello"). */
data class DetailRow(val label: String, val value: String)

/**
 * Everything the approval card (and its notification) needs, already in plain
 * language. The raw tool name and JSON arguments the daemon sends are internal
 * identifiers; nothing in here exposes them verbatim.
 */
data class ApprovalPresentation(
    /** What is being asked, e.g. `Use "echo"`. */
    val headline: String,
    /** Where it comes from, e.g. `from Echorail`, or null for built-ins. */
    val source: String?,
    /** Arguments as labelled rows, in the order the daemon sent them. */
    val details: List<DetailRow>,
    /** Free-text review that is not structured (shown as-is, bounded). */
    val rawDetails: String?,
    /** True when the daemon sent no review text at all. */
    val blind: Boolean,
    val alwaysLabel: String,
    /** One honest sentence about what "Always" will do. */
    val alwaysHint: String,
    /** One line for notifications and accessibility. */
    val summary: String,
)

/**
 * Pure JVM presentation logic for approval cards. Contains no android.* imports
 * so it is unit-tested directly; the Compose layer only lays the result out.
 */
object ApprovalPresenter {

    const val MAX_VALUE_CHARS = 280
    private const val MAX_RAW_CHARS = 600
    private const val MAX_SUMMARY_CHARS = 120
    private const val MCP_PREFIX = "mcp__"
    private const val ELLIPSIS = "\u2026"
    private const val DASH = "\u2014"
    private val ACRONYMS = setOf("url", "uri", "id", "api", "html", "json", "sql", "ip", "ui", "uuid", "csv")
    private val KEY_VALUE_LINE = Regex("""^\s*([A-Za-z_][\w.\-]*)\s*=\s*(.*)$""")

    data class ToolRef(val connector: String?, val tool: String)

    /** `mcp__<connector>__<tool>` -> (connector, tool); anything else -> (null, name). */
    fun parseToolName(raw: String): ToolRef {
        val name = raw.trim()
        if (name.startsWith(MCP_PREFIX)) {
            val rest = name.removePrefix(MCP_PREFIX)
            val idx = rest.indexOf("__")
            if (idx > 0 && idx < rest.length - 2) {
                return ToolRef(rest.substring(0, idx), rest.substring(idx + 2))
            }
        }
        return ToolRef(null, name)
    }

    /** `send_email` / `sendEmail` / `send-email` -> `send email`. */
    fun humanize(identifier: String): String =
        identifier
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .replace(Regex("\\s+"), " ")
            .lowercase()

    /** `google_calendar` -> `Google Calendar`. */
    fun displayConnector(connector: String): String =
        humanize(connector).split(' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
            if (word in ACRONYMS) word.uppercase() else word.replaceFirstChar { it.uppercase() }
        }

    private fun displayLabel(key: String): String {
        val words = humanize(key).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return key
        return words.mapIndexed { i, w ->
            when {
                w in ACRONYMS -> w.uppercase()
                i == 0 -> w.replaceFirstChar { it.uppercase() }
                else -> w
            }
        }.joinToString(" ")
    }

    fun present(card: CardInfo): ApprovalPresentation {
        val tool = card.tool.trim()
        val ref = if (tool.isNotEmpty()) parseToolName(tool) else null
        val sourceName = ref?.connector?.let { displayConnector(it) }

        val headline: String
        val source: String?
        val alwaysHint: String
        when {
            ref != null -> {
                val words = humanize(ref.tool).ifEmpty { ref.tool }
                headline = "Use \u201C$words\u201D"
                source = sourceName?.let { "from $it" }
                alwaysHint = "Stop asking about \u201C$words\u201D" + (sourceName?.let { " from $it" } ?: "") + "."
            }
            card.cred.isNotBlank() -> {
                headline = "Use \u201C${card.cred.trim()}\u201D credential"
                source = card.cell.trim().takeIf { it.isNotEmpty() }?.let { "from $it" }
                alwaysHint = "Stop asking about this credential."
            }
            else -> {
                headline = "Use a stored credential"
                source = card.cell.trim().takeIf { it.isNotEmpty() }?.let { "from $it" }
                alwaysHint = "Stop asking about this."
            }
        }

        val rows = mutableListOf<DetailRow>()
        if (card.dest.isNotBlank()) rows += DetailRow("Sending to", card.dest.trim())
        val (reviewRows, raw) = parseReview(card.review)
        rows += reviewRows

        val p = ApprovalPresentation(
            headline = headline,
            source = source,
            details = rows,
            rawDetails = raw,
            blind = card.review.isBlank(),
            alwaysLabel = "Always allow",
            alwaysHint = alwaysHint,
            summary = "",
        )
        return p.copy(summary = buildSummary(p))
    }

    /** Short label for confirmation notifications: `echo (Echorail)`. */
    fun shortLabel(card: CardInfo): String {
        val tool = card.tool.trim()
        if (tool.isEmpty()) return card.cred.trim().ifEmpty { "credential" }
        val ref = parseToolName(tool)
        val words = humanize(ref.tool).ifEmpty { ref.tool }
        return ref.connector?.let { "$words (${displayConnector(it)})" } ?: words
    }

    private fun buildSummary(p: ApprovalPresentation): String {
        val sb = StringBuilder(p.headline)
        p.source?.let { sb.append(' ').append(it) }
        val first = p.details.firstOrNull { it.label != "Sending to" } ?: p.details.firstOrNull()
        when {
            first != null -> sb.append(" $DASH ").append(first.label.lowercase()).append(": ").append(first.value)
            p.rawDetails != null -> sb.append(" $DASH ").append(p.rawDetails)
        }
        val oneLine = sb.toString().replace(Regex("\\s+"), " ")
        return if (oneLine.length <= MAX_SUMMARY_CHARS) oneLine else oneLine.take(MAX_SUMMARY_CHARS - 1) + ELLIPSIS
    }

    /** Returns (rows, rawFallback). Exactly one of them is non-empty for a non-blank review. */
    private fun parseReview(review: String): Pair<List<DetailRow>, String?> {
        val text = review.trim()
        if (text.isEmpty()) return emptyList<DetailRow>() to null

        if (text.startsWith("{")) {
            try {
                val obj = JSONObject(text)
                // A null argument means "not provided": showing it as a row is noise.
                val rows = obj.keys().asSequence().toList()
                    .filterNot { obj.isNull(it) }
                    .map { key -> DetailRow(displayLabel(key), formatValue(obj.opt(key))) }
                // An object whose arguments are all null has nothing to show, which is
                // different from unparseable text (that is kept as raw).
                return rows to null
            } catch (_: JSONException) {
                return emptyList<DetailRow>() to cut(text, MAX_RAW_CHARS)
            }
        }

        val lines = text.lines().filter { it.isNotBlank() }
        val matches = lines.map { KEY_VALUE_LINE.matchEntire(it) }
        if (lines.isNotEmpty() && matches.all { it != null }) {
            val rows = matches.filterNotNull().map { m ->
                DetailRow(displayLabel(m.groupValues[1]), cut(m.groupValues[2].trim(), MAX_VALUE_CHARS))
            }
            return rows to null
        }
        return emptyList<DetailRow>() to cut(text, MAX_RAW_CHARS)
    }

    private fun formatValue(v: Any?): String = when (v) {
        null, JSONObject.NULL -> DASH
        is Boolean -> if (v) "Yes" else "No"
        is String -> cut(v.trim(), MAX_VALUE_CHARS)
        is JSONObject, is JSONArray -> cut(v.toString(), MAX_VALUE_CHARS)
        else -> cut(v.toString(), MAX_VALUE_CHARS)
    }

    private fun cut(s: String, max: Int): String = if (s.length <= max) s else s.take(max) + ELLIPSIS
}
