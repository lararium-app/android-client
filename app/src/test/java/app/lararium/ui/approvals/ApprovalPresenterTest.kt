package app.lararium.ui.approvals

import app.lararium.hearth.watch.CardInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalPresenterTest {

    private fun card(
        tool: String = "",
        review: String = "",
        cell: String = "",
        cred: String = "",
        dest: String = "",
    ) = CardInfo(id = "c1", cell = cell, cred = cred, dest = dest, tool = tool, review = review)

    // ---- tool names ----------------------------------------------------

    @Test
    fun parseToolName_splitsMcpConnectorAndTool() {
        val ref = ApprovalPresenter.parseToolName("mcp__echorail__echo")
        assertEquals("echorail", ref.connector)
        assertEquals("echo", ref.tool)
    }

    @Test
    fun parseToolName_keepsDoubleUnderscoreInsideToolName() {
        val ref = ApprovalPresenter.parseToolName("mcp__files__read__text")
        assertEquals("files", ref.connector)
        assertEquals("read__text", ref.tool)
    }

    @Test
    fun parseToolName_plainNameHasNoConnector() {
        val ref = ApprovalPresenter.parseToolName("web_fetch")
        assertNull(ref.connector)
        assertEquals("web_fetch", ref.tool)
    }

    @Test
    fun parseToolName_malformedMcpNamesFallBackToPlain() {
        assertNull(ApprovalPresenter.parseToolName("mcp__").connector)
        assertNull(ApprovalPresenter.parseToolName("mcp____x").connector)
        assertNull(ApprovalPresenter.parseToolName("mcp__x__").connector)
    }

    @Test
    fun humanize_turnsIdentifiersIntoWords() {
        assertEquals("send email", ApprovalPresenter.humanize("send_email"))
        assertEquals("read file", ApprovalPresenter.humanize("readFile"))
        assertEquals("list all tags", ApprovalPresenter.humanize("list-all-tags"))
        assertEquals("echo", ApprovalPresenter.humanize("echo"))
    }

    @Test
    fun displayConnector_isTitleCased() {
        assertEquals("Echorail", ApprovalPresenter.displayConnector("echorail"))
        assertEquals("Google Calendar", ApprovalPresenter.displayConnector("google_calendar"))
    }

    // ---- headline / source ---------------------------------------------

    @Test
    fun present_mcpToolReadsAsPlainLanguage() {
        val p = ApprovalPresenter.present(card(tool = "mcp__echorail__echo", review = """{"message": "hello"}"""))
        assertEquals("Use \u201Cecho\u201D", p.headline)
        assertEquals("from Echorail", p.source)
        assertEquals(listOf(DetailRow("Message", "hello")), p.details)
        assertNull(p.rawDetails)
        assertFalse(p.blind)
    }

    @Test
    fun present_neverShowsTheRawInternalName() {
        val p = ApprovalPresenter.present(card(tool = "mcp__echorail__echo", review = """{"message":"hi"}"""))
        val everything = listOf(p.headline, p.source.orEmpty(), p.alwaysHint, p.summary) +
            p.details.flatMap { listOf(it.label, it.value) }
        everything.forEach { assertFalse("leaked raw name in: $it", it.contains("mcp__")) }
    }

    @Test
    fun present_plainToolHasNoSource() {
        val p = ApprovalPresenter.present(card(tool = "web_fetch", review = """{"url":"https://example.com"}"""))
        assertEquals("Use \u201Cweb fetch\u201D", p.headline)
        assertNull(p.source)
        assertEquals(listOf(DetailRow("URL", "https://example.com")), p.details)
    }

    @Test
    fun present_credentialCardWithoutToolIsStillReadable() {
        val p = ApprovalPresenter.present(card(cell = "hearthd", cred = "echorail", dest = "api.example.com"))
        assertEquals("Use \u201Cechorail\u201D credential", p.headline)
        assertEquals("from hearthd", p.source)
        assertTrue(p.details.contains(DetailRow("Sending to", "api.example.com")))
    }

    @Test
    fun present_emptyCardDegradesGracefully() {
        val p = ApprovalPresenter.present(card())
        assertEquals("Use a stored credential", p.headline)
        assertNull(p.source)
        assertTrue(p.blind)
    }

    // ---- details --------------------------------------------------------

    @Test
    fun details_jsonObjectBecomesLabelledRows() {
        val p = ApprovalPresenter.present(
            card(tool = "mcp__mail__send_email", review = """{"to":"a@example.com","subject":"Hi","dry_run":true,"count":3}""")
        )
        val rows = p.details.associate { it.label to it.value }
        assertEquals("a@example.com", rows["To"])
        assertEquals("Hi", rows["Subject"])
        assertEquals("Yes", rows["Dry run"])
        assertEquals("3", rows["Count"])
    }

    @Test
    fun details_nestedValuesAreCompactNotRawDumped() {
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"opts":{"a":1,"b":[1,2]}}"""))
        assertEquals(1, p.details.size)
        assertEquals("Opts", p.details[0].label)
        assertTrue(p.details[0].value.contains("\"a\":1"))
    }

    @Test
    fun details_nullArgumentsAreOmitted() {
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"cc":null,"to":"a@example.com"}"""))
        assertEquals(listOf(DetailRow("To", "a@example.com")), p.details)
    }

    @Test
    fun details_allNullArgumentsMeansNothingToShow_notBlindAndNotRaw() {
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"cc":null}"""))
        assertTrue(p.details.isEmpty())
        assertNull(p.rawDetails)
        assertFalse(p.blind)
    }

    @Test
    fun details_keyValueLinesFromWorkerCardsAreParsed() {
        val p = ApprovalPresenter.present(card(tool = "echo", review = "message=hello\nvolume=3"))
        assertEquals(listOf(DetailRow("Message", "hello"), DetailRow("Volume", "3")), p.details)
        assertNull(p.rawDetails)
    }

    @Test
    fun details_freeTextIsKeptAsRawDetails() {
        val p = ApprovalPresenter.present(card(tool = "t", review = "Delete everything in /tmp"))
        assertTrue(p.details.isEmpty())
        assertEquals("Delete everything in /tmp", p.rawDetails)
        assertFalse(p.blind)
    }

    @Test
    fun details_longValuesAreTruncated() {
        val long = "x".repeat(1000)
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"body":"$long"}"""))
        val v = p.details.single().value
        assertTrue(v.length <= ApprovalPresenter.MAX_VALUE_CHARS + 1)
        assertTrue(v.endsWith("\u2026"))
    }

    @Test
    fun details_malformedJsonFallsBackToRaw() {
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"a": """))
        assertTrue(p.details.isEmpty())
        assertEquals("""{"a":""", p.rawDetails)
    }

    @Test
    fun blank_reviewMeansBlind() {
        assertTrue(ApprovalPresenter.present(card(tool = "echo", review = "   ")).blind)
    }

    // ---- always wording -------------------------------------------------

    @Test
    fun always_hintNamesWhatWillBeSkipped() {
        val p = ApprovalPresenter.present(card(tool = "mcp__echorail__echo", review = """{"message":"hi"}"""))
        assertEquals("Always allow", p.alwaysLabel)
        assertEquals("Stop asking about \u201Cecho\u201D from Echorail.", p.alwaysHint)
    }

    // ---- notification / confirmation text -------------------------------

    @Test
    fun summary_isShortAndHuman() {
        val p = ApprovalPresenter.present(card(tool = "mcp__echorail__echo", review = """{"message":"hello"}"""))
        assertEquals("Use \u201Cecho\u201D from Echorail \u2014 message: hello", p.summary)
    }

    @Test
    fun summary_isBoundedForNotifications() {
        val p = ApprovalPresenter.present(card(tool = "t", review = """{"body":"${"y".repeat(500)}"}"""))
        assertTrue(p.summary.length <= 120)
    }

    @Test
    fun shortLabel_forConfirmations() {
        assertEquals("echo (Echorail)", ApprovalPresenter.shortLabel(card(tool = "mcp__echorail__echo")))
        assertEquals("web fetch", ApprovalPresenter.shortLabel(card(tool = "web_fetch")))
    }
}
