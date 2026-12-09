package app.lararium.hearth

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Pure JVM unit tests for [TurnRetryPolicy] (issues #45, #63).
 */
class TurnRetryPolicyTest {

    @Test
    fun happyPath_neverRetries() {
        val policy = TurnRetryPolicy()

        assertEquals(TurnRetryPolicy.Phase.SENDING_INITIAL, policy.onSendStart())
        assertEquals(TurnRetryPolicy.Action.NoOp, policy.onFirstToken())
        assertTrue(policy.receivedFirstToken)

        // Watchdog tick after first token is a no-op
        assertEquals(TurnRetryPolicy.Action.NoOp, policy.onWatchdogTick(45_000L))

        val doneAction = policy.onTurnDone("Hello from hearth")
        assertEquals(TurnRetryPolicy.Action.Complete("Hello from hearth"), doneAction)
        assertEquals(0, policy.retriesUsed)
        assertEquals(TurnRetryPolicy.Phase.COMPLETED, policy.phase)
    }

    @Test
    fun transientFailure_triggersExactlyOneRetry_thenSucceedsOrFailsIfRetryAlsoFails() {
        // Case 1: Transient failure on attempt 0 -> 1 retry -> retry succeeds (no failure surfaced)
        val policySuccessOnRetry = TurnRetryPolicy(retryDelayMs = 1_500L)
        policySuccessOnRetry.onSendStart()

        val firstFailAction = policySuccessOnRetry.onFailure("Connection reset")
        assertEquals(
            TurnRetryPolicy.Action.CheckEventLogBeforeRetry(1_500L),
            firstFailAction
        )
        assertEquals(1, policySuccessOnRetry.retriesUsed)

        val emptyEventsJson = JSONObject().put("events", JSONArray()).put("in_flight", false).toString()
        val retryDecision = policySuccessOnRetry.onEventLogFetched(emptyEventsJson, "first message")
        assertEquals(TurnRetryPolicy.Action.Resend, retryDecision)

        assertEquals(TurnRetryPolicy.Phase.SENDING_RETRY, policySuccessOnRetry.onSendStart())
        policySuccessOnRetry.onFirstToken()
        val doneOnRetry = policySuccessOnRetry.onTurnDone("Answered on retry")
        assertEquals(TurnRetryPolicy.Action.Complete("Answered on retry"), doneOnRetry)
        assertEquals(1, policySuccessOnRetry.retriesUsed)
        assertEquals(TurnRetryPolicy.Phase.COMPLETED, policySuccessOnRetry.phase)

        // Case 2: Transient failure on attempt 0 -> 1 retry -> retry ALSO fails -> Fail surfaced
        val policyFailBoth = TurnRetryPolicy(retryDelayMs = 1_500L)
        policyFailBoth.onSendStart()

        val step1 = policyFailBoth.onZeroTokenClose()
        assertEquals(TurnRetryPolicy.Action.CheckEventLogBeforeRetry(1_500L), step1)
        assertEquals(1, policyFailBoth.retriesUsed)

        val step2 = policyFailBoth.onEventLogFetched(emptyEventsJson, "first message")
        assertEquals(TurnRetryPolicy.Action.Resend, step2)

        policyFailBoth.onSendStart()
        val step3 = policyFailBoth.onFailure("Hearth request failed.")
        assertEquals(TurnRetryPolicy.Action.Fail("Hearth request failed."), step3)
        assertEquals(1, policyFailBoth.retriesUsed)
        assertEquals(TurnRetryPolicy.Phase.FAILED, policyFailBoth.phase)
    }

    private val t0 = 1_800_000_000_000L // fixed attempt start (epoch ms)

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

    private fun log(vararg entries: Triple<String, String, Long?>, inFlight: Boolean = false): String =
        JSONObject().apply {
            put("in_flight", inFlight)
            put(
                "events",
                JSONArray().apply {
                    entries.forEachIndexed { i, (role, text, ts) ->
                        put(
                            JSONObject().apply {
                                put("t", "msg")
                                put("role", role)
                                put("text", text)
                                put("seq", i + 1)
                                if (ts != null) put("ts", iso(ts))
                            }
                        )
                    }
                }
            )
        }.toString()

    private fun failedFirstAttempt(): TurnRetryPolicy {
        val policy = TurnRetryPolicy(retryDelayMs = 1_000L, commitWaitDeadlineMs = 150_000L, clock = { t0 })
        policy.onSendStart()
        assertEquals(TurnRetryPolicy.Action.CheckEventLogBeforeRetry(1_000L), policy.onZeroTokenClose())
        return policy
    }

    @Test
    fun messageAlreadyPresentInEventLog_yieldsWaitForCommitNotResend() {
        val policy = failedFirstAttempt()
        val eventsWithUserMessage = log(Triple("user", "tell me a story", t0 + 1_000L), inFlight = true)

        val decision = policy.onEventLogFetched(eventsWithUserMessage, "tell me a story")
        assertEquals(TurnRetryPolicy.Action.WaitForCommit(150_000L), decision)
        assertEquals(TurnRetryPolicy.Phase.WAITING_FOR_COMMIT, policy.phase)

        // Commit arrives -> Complete
        val complete = policy.onCommitWaitResult("Once upon a time...")
        assertEquals(TurnRetryPolicy.Action.Complete("Once upon a time..."), complete)
        assertEquals(TurnRetryPolicy.Phase.COMPLETED, policy.phase)

        // If wait-for-commit times out with null -> Fail
        val timeoutPolicy = failedFirstAttempt()
        assertEquals(
            TurnRetryPolicy.Action.WaitForCommit(150_000L),
            timeoutPolicy.onEventLogFetched(eventsWithUserMessage, "tell me a story")
        )
        assertEquals(
            TurnRetryPolicy.Action.Fail("still answering"),
            timeoutPolicy.onCommitWaitResult(null, "still answering")
        )
        assertEquals(TurnRetryPolicy.Phase.FAILED, timeoutPolicy.phase)
    }

    // --- #182: recovery must match THIS attempt, never an earlier identical message ---

    private val tenMinutesMs = 10 * 60_000L

    @Test
    fun identicalEarlierAnsweredMessage_isNotMistakenForUndeliveredAttempt_andIsResent() {
        val policy = failedFirstAttempt()
        // Same text sent and answered ten minutes ago; this attempt never reached the hearth.
        val earlierOnly = log(
            Triple("user", "use echo tool to say hello", t0 - tenMinutesMs),
            Triple("assistant", "first answer", t0 - tenMinutesMs + 2_000L),
        )

        assertEquals(
            TurnRetryPolicy.Action.Resend,
            policy.onEventLogFetched(earlierOnly, "use echo tool to say hello")
        )
        assertEquals(TurnRetryPolicy.Phase.SENDING_RETRY, policy.phase)
    }

    @Test
    fun identicalText_deliveredThisAttempt_waitsForCommitInsteadOfResending() {
        val policy = failedFirstAttempt()
        val earlierAndCurrent = log(
            Triple("user", "continue", t0 - tenMinutesMs),
            Triple("assistant", "first answer", t0 - tenMinutesMs + 2_000L),
            Triple("user", "continue", t0 + 500L),
        )

        assertEquals(
            TurnRetryPolicy.Action.WaitForCommit(150_000L),
            policy.onEventLogFetched(earlierAndCurrent, "continue")
        )
    }

    @Test
    fun logEntryWithoutTimestamp_cannotBeProvenToBeThisAttempt_soItIsResent() {
        val policy = failedFirstAttempt()
        val untimed = log(Triple("user", "hi", null), Triple("assistant", "old", null))

        assertEquals(TurnRetryPolicy.Action.Resend, policy.onEventLogFetched(untimed, "hi"))
    }

    @Test
    fun attemptStart_isRecordedPerSend() {
        var now = t0
        val policy = TurnRetryPolicy(clock = { now })
        assertEquals(0L, policy.attemptStartedAtMs)
        policy.onSendStart()
        assertEquals(t0, policy.attemptStartedAtMs)
        now = t0 + 5_000L
        policy.onSendStart()
        assertEquals(t0 + 5_000L, policy.attemptStartedAtMs)
    }

    @Test
    fun watchdog_doesNotAdoptAnEarlierIdenticalTurnsReply() {
        val policy = TurnRetryPolicy(watchdogTimeoutMs = 45_000L, clock = { t0 })
        policy.onSendStart()
        val earlierOnly = log(
            Triple("user", "ping", t0 - tenMinutesMs),
            Triple("assistant", "stale answer", t0 - tenMinutesMs + 2_000L),
        )

        val action = policy.onWatchdogTick(45_000L, earlierOnly, "ping")

        assertTrue("must fail visibly, not adopt the stale reply: $action", action is TurnRetryPolicy.Action.Fail)
        assertEquals(TurnRetryPolicy.Phase.FAILED, policy.phase)
    }

    @Test
    fun watchdog_completesWithThisAttemptsOwnReply() {
        val policy = TurnRetryPolicy(watchdogTimeoutMs = 45_000L, clock = { t0 })
        policy.onSendStart()
        val both = log(
            Triple("user", "ping", t0 - tenMinutesMs),
            Triple("assistant", "stale answer", t0 - tenMinutesMs + 2_000L),
            Triple("user", "ping", t0 + 100L),
            Triple("assistant", "fresh answer", t0 + 30_000L),
        )

        assertEquals(
            TurnRetryPolicy.Action.Complete("fresh answer"),
            policy.onWatchdogTick(45_000L, both, "ping")
        )
    }

    @Test
    fun watchdog45s_withNoTokensAndNoCommit_yieldsRetryThenFailSequence() {
        val policy = TurnRetryPolicy(watchdogTimeoutMs = 45_000L, retryDelayMs = 1_500L)
        val emptyEvents = JSONObject().put("events", JSONArray()).put("in_flight", false).toString()

        // Initial send starts
        policy.onSendStart()

        // Before 45 s -> NoOp
        assertEquals(TurnRetryPolicy.Action.NoOp, policy.onWatchdogTick(44_999L, emptyEvents, "ping"))

        // At 45 s with 0 tokens and no commit -> Fail immediately, never a silent resend
        val timeout = policy.onWatchdogTick(45_000L, emptyEvents, "ping")
        assertTrue(timeout is TurnRetryPolicy.Action.Fail)
        assertEquals(0, policy.retriesUsed)
        assertEquals(TurnRetryPolicy.Phase.FAILED, policy.phase)
    }
}
