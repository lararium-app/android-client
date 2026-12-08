package app.lararium.hearth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Pins [TurnRetryPolicy.deliveryOf]: before the user's Retry re-sends anything, the
 * session log decides whether the hearth already accepted that exact attempt. A turn
 * that finished while the app was backgrounded must never be executed a second time
 * (a tool call such as "send this email" would otherwise run twice).
 */
class TurnRetryPolicyDeliveryTest {

    private val sentAt = Instant.parse("2026-12-08T18:41:25Z").toEpochMilli()

    private fun log(vararg events: String, inFlight: Boolean = false): String =
        """{"events":[${events.joinToString(",")}],"in_flight":$inFlight}"""

    private fun user(text: String, ts: String, seq: Int = 1) =
        """{"t":"msg","role":"user","text":"$text","ts":"$ts","seq":$seq}"""

    private fun assistant(text: String, ts: String, seq: Int = 2) =
        """{"t":"msg","role":"assistant","text":"$text","ts":"$ts","seq":$seq}"""

    @Test
    fun noMatchingUserMessage_isNotDelivered() {
        val json = log(user("something else", "2026-12-08T18:41:26Z"))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun acceptedAndAnswered_isCommittedWithTheReply() {
        val json = log(
            user("hello", "2026-12-08T18:41:25Z", 1),
            assistant("Echo: hello", "2026-12-08T18:42:56Z", 4),
        )
        assertEquals(
            TurnRetryPolicy.Delivery.Committed("Echo: hello"),
            TurnRetryPolicy.deliveryOf(json, "hello", sentAt),
        )
    }

    @Test
    fun acceptedButNotAnsweredYet_isInFlight() {
        val json = log(user("hello", "2026-12-08T18:41:25Z"), inFlight = true)
        assertEquals(TurnRetryPolicy.Delivery.InFlight, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun identicalOlderMessage_fromBeforeThisAttempt_doesNotCount() {
        // The user legitimately sent the same text earlier and it was answered.
        // That finished turn is not "this" attempt, so Retry must really send.
        val json = log(
            user("hello", "2026-12-08T09:00:00Z", 1),
            assistant("old reply", "2026-12-08T09:00:05Z", 2),
        )
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun newAttemptWithoutReply_isNotMistakenForTheOldRepliedTurn() {
        val json = log(
            user("hello", "2026-12-08T09:00:00Z", 1),
            assistant("old reply", "2026-12-08T09:00:05Z", 2),
            user("hello", "2026-12-08T18:41:25Z", 3),
        )
        assertEquals(TurnRetryPolicy.Delivery.InFlight, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun smallClockSkewBetweenPhoneAndHearth_isTolerated() {
        val json = log(user("hello", "2026-12-08T18:40:55Z"), assistant("ok", "2026-12-08T18:41:30Z"))
        assertEquals(TurnRetryPolicy.Delivery.Committed("ok"), TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun largeGapBeforeTheAttempt_isNotTolerated() {
        val json = log(user("hello", "2026-12-08T18:30:00Z"), assistant("ok", "2026-12-08T18:30:05Z"))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun whitespaceDifferencesInTheTextAreIgnored() {
        val json = log(user("  hello  ", "2026-12-08T18:41:25Z"), assistant("ok", "2026-12-08T18:41:30Z"))
        assertEquals(TurnRetryPolicy.Delivery.Committed("ok"), TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun garbageOrMissingLog_isNotDelivered() {
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(null, "hello", sentAt))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf("", "hello", sentAt))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf("{not json", "hello", sentAt))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(log(), "", sentAt))
    }

    @Test
    fun eventWithoutTimestamp_isTreatedAsNotDelivered_neverAsDuplicateOfSomethingUnknown() {
        val json = log("""{"t":"msg","role":"user","text":"hello","seq":1}""")
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(json, "hello", sentAt))
    }

    @Test
    fun unknownAttemptStart_neverClaimsDelivery() {
        val json = log(user("hello", "2026-12-08T18:41:25Z"), assistant("ok", "2026-12-08T18:41:30Z"))
        assertEquals(TurnRetryPolicy.Delivery.NotDelivered, TurnRetryPolicy.deliveryOf(json, "hello", 0L))
    }

    @Test
    fun sendGate_recordsWhenTheAttemptStarted() {
        val gate = SendGate(clock = { 4242L })
        gate.record("hello")
        assertEquals(4242L, gate.fail().sentAtMs)
        assertTrue(gate.failedSend != null)
        assertEquals(4242L, gate.markUndeliverable().sentAtMs)
    }
}
