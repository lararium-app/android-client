package app.lararium.hearth.watch

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #164: notify for a turn's pending approval only when the app is off screen. */
class TurnApprovalNoticeTest {

    private fun event(id: String? = "a_123", name: String = "mcp__echorail__echo", args: String = "message=hi") =
        JSONObject().apply {
            if (id != null) put("approval_id", id)
            put("name", name)
            put("args_summary", args)
        }

    @Test
    fun cardFrom_buildsATurnShapedCard() {
        val card = TurnApprovalNotice.cardFrom(event())
        assertNotNull(card)
        assertEquals("a_123", card!!.id)
        assertEquals("mcp__echorail__echo", card.tool)
        assertEquals("message=hi", card.review)
        // Turn cards carry no custody lane, matching what the pending-cards endpoint serves.
        assertEquals("", card.cell)
        assertEquals("", card.cred)
        assertEquals("", card.dest)
    }

    @Test
    fun cardFrom_withoutAnApprovalId_isNull() {
        assertNull(TurnApprovalNotice.cardFrom(event(id = null)))
        assertNull(TurnApprovalNotice.cardFrom(event(id = "   ")))
    }

    @Test
    fun cardFrom_usesTheApprovalIdSoBothDeliveryPathsShareOneNotificationId() {
        val card = TurnApprovalNotice.cardFrom(event(id = "a_same"))!!
        assertEquals("a_same", card.id)
        assertEquals(WatchLogic.cardNotificationId("a_same"), WatchLogic.cardNotificationId(card.id))
    }

    @Test
    fun shouldNotify_onlyWhenTheAppIsNotOnScreen() {
        val card = TurnApprovalNotice.cardFrom(event())
        assertTrue(TurnApprovalNotice.shouldNotify(card, appVisible = false))
        assertFalse(TurnApprovalNotice.shouldNotify(card, appVisible = true))
    }

    @Test
    fun shouldNotify_neverWithoutACard() {
        assertFalse(TurnApprovalNotice.shouldNotify(null, appVisible = false))
    }
}
