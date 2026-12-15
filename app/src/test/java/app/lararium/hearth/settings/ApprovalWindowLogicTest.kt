package app.lararium.hearth.settings

import app.lararium.hearth.Endpoint
import app.lararium.hearth.HttpResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ApprovalWindowLogicTest {

    private val okBody =
        """{"approval_timeout_seconds":300,"min":60,"max":3600,"source":"default"}"""

    // -----------------------------------------------------------------------
    //  GET parsing
    // -----------------------------------------------------------------------

    @Test
    fun parseView_validBody_readsAllFields() {
        val view = ApprovalWindowLogic.parseView(okBody)
        assertNotNull(view)
        assertEquals(300, view!!.seconds)
        assertEquals(60, view.min)
        assertEquals(3600, view.max)
        assertEquals("default", view.source)
    }

    @Test
    fun parseView_missingSeconds_isMalformed() {
        assertNull(ApprovalWindowLogic.parseView("""{"min":60,"max":3600}"""))
    }

    @Test
    fun parseView_nonIntegerValue_isMalformed() {
        assertNull(
            ApprovalWindowLogic.parseView(
                """{"approval_timeout_seconds":"300","min":60,"max":3600}"""
            )
        )
    }

    @Test
    fun parseView_garbageBody_isMalformed() {
        assertNull(ApprovalWindowLogic.parseView("<html>502</html>"))
        assertNull(ApprovalWindowLogic.parseView(""))
    }

    @Test
    fun parseView_missingSource_stillParsesWithEmptySource() {
        val view = ApprovalWindowLogic.parseView(
            """{"approval_timeout_seconds":90,"min":60,"max":3600}"""
        )
        assertNotNull(view)
        assertEquals(90, view!!.seconds)
        assertEquals("", view.source)
    }

    // -----------------------------------------------------------------------
    //  400 clamp parsing
    // -----------------------------------------------------------------------

    @Test
    fun parseClamp_validBody_readsErrorAndBounds() {
        val clamp = ApprovalWindowLogic.parseClamp(
            """{"error":"approval_timeout_seconds out of range","min":60,"max":3600}"""
        )
        assertNotNull(clamp)
        assertEquals(60, clamp!!.min)
        assertEquals(3600, clamp.max)
        assertEquals("approval_timeout_seconds out of range", clamp.error)
    }

    @Test
    fun parseClamp_bodyWithoutBounds_cannotHonorRange() {
        assertNull(ApprovalWindowLogic.parseClamp("""{"error":"nope"}"""))
        assertNull(ApprovalWindowLogic.parseClamp("not json"))
    }

    // -----------------------------------------------------------------------
    //  Client: fetch outcomes (seam-injected HTTP, no network)
    // -----------------------------------------------------------------------

    private fun client(
        get: (String, Map<String, String>) -> HttpResponse = { _, _ -> HttpResponse(200, okBody) },
        put: (String, String, Map<String, String>) -> HttpResponse = { _, _, _ -> HttpResponse(200, okBody) },
    ) = ApprovalWindowClient(Endpoint("https://hearth.invalid", "tok", "test"), get, put)

    @Test
    fun client_fetch200_returnsParsedView() = runBlocking {
        var seenUrl = ""
        var seenAuth: String? = null
        val result = client(
            get = { url, headers ->
                seenUrl = url
                seenAuth = headers["Authorization"]
                HttpResponse(200, okBody)
            }
        ).fetch()
        assertEquals(
            ApprovalWindowLogic.Fetch.Loaded(
                ApprovalWindowLogic.View(300, 60, 3600, "default")
            ),
            result
        )
        assertEquals("https://hearth.invalid/v1/settings/approvals", seenUrl)
        assertEquals("Bearer tok", seenAuth)
    }

    @Test
    fun client_fetchNetworkFailure_isFailed() = runBlocking {
        val result = client(get = { _, _ -> throw java.io.IOException("unreachable") }).fetch()
        assertEquals(ApprovalWindowLogic.Fetch.Failed, result)
    }

    @Test
    fun client_fetchServerError_isFailed() = runBlocking {
        val result = client(get = { _, _ -> HttpResponse(500, "boom") }).fetch()
        assertEquals(ApprovalWindowLogic.Fetch.Failed, result)
    }

    @Test
    fun client_fetchMalformedBody_isFailed() = runBlocking {
        val result = client(get = { _, _ -> HttpResponse(200, "not-json") }).fetch()
        assertEquals(ApprovalWindowLogic.Fetch.Failed, result)
    }

    // -----------------------------------------------------------------------
    //  Client: save outcomes
    // -----------------------------------------------------------------------

    @Test
    fun client_put200_appliesServerBody_andSendsSecondsJson() = runBlocking {
        var seenBody = ""
        val serverView = """{"approval_timeout_seconds":600,"min":60,"max":3600,"source":"persisted"}"""
        val result = client(
            put = { _, body, _ ->
                seenBody = body
                HttpResponse(200, serverView)
            }
        ).save(600)
        assertEquals("""{"approval_timeout_seconds":600}""", seenBody)
        assertEquals(
            ApprovalWindowLogic.Save.Applied(
                ApprovalWindowLogic.View(600, 60, 3600, "persisted")
            ),
            result
        )
    }

    @Test
    fun client_put400_surfacesClampFromServerBody() = runBlocking {
        val clampBody = """{"error":"approval_timeout_seconds out of range","min":60,"max":3600}"""
        val result = client(put = { _, _, _ -> HttpResponse(400, clampBody) }).save(7200)
        assertEquals(
            ApprovalWindowLogic.Save.Rejected(
                ApprovalWindowLogic.Clamp("approval_timeout_seconds out of range", 60, 3600)
            ),
            result
        )
    }

    @Test
    fun client_putNetworkFailure_isFailed() = runBlocking {
        val result = client(put = { _, _, _ -> throw java.io.IOException("unreachable") }).save(300)
        assertEquals(ApprovalWindowLogic.Save.Failed, result)
    }

    @Test
    fun client_putUnexpectedStatus_isFailed() = runBlocking {
        val result = client(put = { _, _, _ -> HttpResponse(403, "") }).save(300)
        assertEquals(ApprovalWindowLogic.Save.Failed, result)
    }

    // -----------------------------------------------------------------------
    //  State transitions
    // -----------------------------------------------------------------------

    @Test
    fun onFetched_loaded_showsServerValue() {
        val view = ApprovalWindowLogic.parseView(okBody)!!
        val state = ApprovalWindowLogic.onFetched(ApprovalWindowLogic.Fetch.Loaded(view))
        assertEquals(ApprovalWindowLogic.State.Known(view), state)
    }

    @Test
    fun onFetched_failed_showsUnavailable_neverAFabricatedNumber() {
        val state = ApprovalWindowLogic.onFetched(ApprovalWindowLogic.Fetch.Failed)
        assertEquals(ApprovalWindowLogic.State.Unavailable, state)
        assertEquals("Unavailable", ApprovalWindowLogic.Copy.label(state))
    }

    @Test
    fun onSaved_applied_updatesDisplayedValueFromServerBody() {
        val old = ApprovalWindowLogic.View(300, 60, 3600, "default")
        val persisted = ApprovalWindowLogic.View(600, 60, 3600, "persisted")
        val state = ApprovalWindowLogic.onSaved(
            ApprovalWindowLogic.State.Known(old),
            ApprovalWindowLogic.Save.Applied(persisted)
        )
        assertEquals(ApprovalWindowLogic.State.Known(persisted), state)
        assertEquals("10 min", ApprovalWindowLogic.Copy.label(state))
    }

    @Test
    fun onSaved_rejected_keepsOldValue_andMessageCarriesServerRange() {
        val old = ApprovalWindowLogic.View(300, 60, 3600, "default")
        val previous = ApprovalWindowLogic.State.Known(old)
        val save = ApprovalWindowLogic.Save.Rejected(
            ApprovalWindowLogic.Clamp("approval_timeout_seconds out of range", 60, 3600)
        )
        assertEquals(previous, ApprovalWindowLogic.onSaved(previous, save))
        assertEquals(
            "That change was refused. The allowed range is 1 min to 60 min.",
            ApprovalWindowLogic.Copy.saveMessage(save)
        )
    }

    @Test
    fun onSaved_rejectedWithoutUsableClamp_stillKeepsOldValue() {
        val previous = ApprovalWindowLogic.State.Known(
            ApprovalWindowLogic.View(600, 60, 3600, "persisted")
        )
        assertEquals(previous, ApprovalWindowLogic.onSaved(previous, ApprovalWindowLogic.Save.Rejected(null)))
        assertEquals("The hearth refused this change.", ApprovalWindowLogic.Copy.saveMessage(ApprovalWindowLogic.Save.Rejected(null)))
    }

    @Test
    fun onSaved_networkFailure_keepsOldValue() {
        val previous = ApprovalWindowLogic.State.Known(
            ApprovalWindowLogic.View(900, 60, 3600, "persisted")
        )
        assertEquals(previous, ApprovalWindowLogic.onSaved(previous, ApprovalWindowLogic.Save.Failed))
    }

    // -----------------------------------------------------------------------
    //  Choices and labels
    // -----------------------------------------------------------------------

    @Test
    fun choicesFor_noServerBounds_offersSpecList() {
        assertEquals(listOf(1, 5, 10, 15, 30, 60), ApprovalWindowLogic.choicesFor(null))
    }

    @Test
    fun choicesFor_narrowerServerBounds_filtersChoices() {
        val view = ApprovalWindowLogic.View(300, 300, 3600, "config")
        assertEquals(listOf(5, 10, 15, 30, 60), ApprovalWindowLogic.choicesFor(view))
    }

    @Test
    fun choicesFor_boundsExcludingEverything_fallsBackToSpecList() {
        // 130..290 s admits none of 60/300/600/900/1800/3600 — menu would be empty.
        val view = ApprovalWindowLogic.View(150, 130, 290, "config")
        assertEquals(listOf(1, 5, 10, 15, 30, 60), ApprovalWindowLogic.choicesFor(view))
    }

    @Test
    fun labels_coverLoadingUnavailableAndNonMinuteValues() {
        assertEquals("Loading…", ApprovalWindowLogic.Copy.label(ApprovalWindowLogic.State.Loading))
        assertEquals("Unavailable", ApprovalWindowLogic.Copy.label(ApprovalWindowLogic.State.Unavailable))
        assertEquals(
            "5 min",
            ApprovalWindowLogic.Copy.label(
                ApprovalWindowLogic.State.Known(ApprovalWindowLogic.View(300, 60, 3600, "default"))
            )
        )
        // A config-seeded value that is not a whole window is shown honestly.
        assertEquals("90 s", ApprovalWindowLogic.Copy.valueLabel(90))
        assertEquals("Approval window set to 10 min", ApprovalWindowLogic.Copy.saveMessage(
            ApprovalWindowLogic.Save.Applied(ApprovalWindowLogic.View(600, 60, 3600, "persisted"))
        ))
        assertEquals("Couldn't reach the hearth. The approval window is unchanged.",
            ApprovalWindowLogic.Copy.saveMessage(ApprovalWindowLogic.Save.Failed))
    }
}
