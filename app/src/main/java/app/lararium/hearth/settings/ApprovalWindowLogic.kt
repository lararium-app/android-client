package app.lararium.hearth.settings

import org.json.JSONObject

/**
 * Pure logic for the runtime approval window (CUSTOS-SPEC amendment v19):
 * `GET/PUT /v1/settings/approvals` answers
 * `{"approval_timeout_seconds":N,"min":M,"max":X,"source":S}`; a PUT outside
 * the closed [min, max] interval is a 400 whose body echoes the clamp
 * (`{"error":…,"min":M,"max":X}`) and the value is rejected, never silently
 * clamped.
 *
 * Everything here is plain JVM (fetch result → parse → state transition) so
 * it is covered without a device: the row never shows a fabricated number,
 * and a rejected or failed PUT keeps the last value the server actually
 * reported. Compose wiring stays thin and calls only these transitions.
 */
object ApprovalWindowLogic {

    /** The frozen response shape of the /v1/settings/approvals pair. */
    data class View(
        val seconds: Int,
        val min: Int,
        val max: Int,
        val source: String,
    )

    /** The clamp echoed by a 400: `{error, min, max}`. */
    data class Clamp(val error: String, val min: Int, val max: Int)

    /** Outcome of one GET; [Failed] covers unreachable, bad status, malformed body. */
    sealed class Fetch {
        data class Loaded(val view: View) : Fetch()
        data object Failed : Fetch()
    }

    /** Outcome of one PUT. [Rejected] is the 400 clamp; the value was not applied. */
    sealed class Save {
        data class Applied(val view: View) : Save()
        data class Rejected(val clamp: Clamp?) : Save()
        data object Failed : Save()
    }

    /** What the Settings row displays. [Unavailable] means "we never learned a value". */
    sealed class State {
        data object Loading : State()
        data class Known(val view: View) : State()
        data object Unavailable : State()
    }

    /** The allowed choices per amendment v19, in minutes. */
    val CHOICE_MINUTES = listOf(1, 5, 10, 15, 30, 60)

    /**
     * Parses `{approval_timeout_seconds,min,max,source}`. Any missing field,
     * non-integer number, or non-object body is malformed → null; the caller
     * must treat null as failure and must not invent a value.
     */
    fun parseView(body: String): View? = try {
        val obj = JSONObject(body)
        val seconds = number(obj, "approval_timeout_seconds")
        val min = number(obj, "min")
        val max = number(obj, "max")
        if (seconds == null || min == null || max == null) {
            null
        } else {
            View(
                seconds = seconds,
                min = min,
                max = max,
                source = obj.optString("source", ""),
            )
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Parses the 400 clamp body `{error,min,max}`. Missing bounds mean we
     * cannot honor what the server sent → null (generic refusal copy).
     */
    fun parseClamp(body: String): Clamp? = try {
        val obj = JSONObject(body)
        val min = number(obj, "min")
        val max = number(obj, "max")
        if (min == null || max == null) {
            null
        } else {
            Clamp(error = obj.optString("error", ""), min = min, max = max)
        }
    } catch (e: Exception) {
        null
    }

    /** GET finished: a parsed view becomes the displayed value; anything else is "unavailable". */
    fun onFetched(fetch: Fetch): State = when (fetch) {
        is Fetch.Loaded -> State.Known(fetch.view)
        is Fetch.Failed -> State.Unavailable
    }

    /**
     * PUT finished. Only a server-answered [Save.Applied] moves the displayed
     * value (to exactly what the server returned, the persisted view); a
     * rejection or failure keeps whatever was shown before — no optimistic lie.
     */
    fun onSaved(previous: State, save: Save): State = when (save) {
        is Save.Applied -> State.Known(save.view)
        is Save.Rejected -> previous
        is Save.Failed -> previous
    }

    /**
     * Menu choices the server bounds allow. While no server bounds are known
     * the frozen spec list is offered; a bounds pair that would leave the
     * menu empty falls back to the full list so the row never dead-ends.
     */
    fun choicesFor(view: View?): List<Int> {
        if (view == null) return CHOICE_MINUTES
        val allowed = CHOICE_MINUTES.filter { it * 60 in view.min..view.max }
        return allowed.ifEmpty { CHOICE_MINUTES }
    }

    private fun number(obj: JSONObject, key: String): Int? {
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toInt()
            else -> null
        }
    }

    /** User-facing copy, kept here so it is covered by unit tests. */
    object Copy {
        const val ROW_TITLE = "Approval window"
        const val LOADING = "Loading…"
        const val UNAVAILABLE = "Unavailable"

        /** "5 min" for whole minutes, "90 s" otherwise — never a rounded lie. */
        fun valueLabel(seconds: Int): String =
            if (seconds % 60 == 0) "${seconds / 60} min" else "$seconds s"

        fun label(state: State): String = when (state) {
            is State.Loading -> LOADING
            is State.Unavailable -> UNAVAILABLE
            is State.Known -> valueLabel(state.view.seconds)
        }

        fun choiceLabel(minutes: Int): String = "$minutes min"

        fun saveMessage(save: Save): String = when (save) {
            is Save.Applied -> "Approval window set to ${valueLabel(save.view.seconds)}"
            is Save.Rejected -> save.clamp?.let {
                "That change was refused. The allowed range is " +
                    "${valueLabel(it.min)} to ${valueLabel(it.max)}."
            } ?: "The hearth refused this change."
            is Save.Failed -> "Couldn't reach the hearth. The approval window is unchanged."
        }
    }
}
