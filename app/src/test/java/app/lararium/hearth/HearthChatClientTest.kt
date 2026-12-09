package app.lararium.hearth

import android.content.SharedPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.io.IOException

/**
 * Unit tests for HearthChatClient:
 * - Session-id persistence & recreate-once on 404 / session errors
 * - Never-loop guarantee
 * - Event-to-delta mapping (Delta, TurnDone, Error)
 * - ToolStart/ToolDone display suppression
 * - ApprovalRequest notice injection
 * - Malformed event tolerance
 * - Friendly error message mapping (no raw exceptions or hostnames)
 * - Cancellation
 */
class HearthChatClientTest {

    private val endpoint = Endpoint("https://127.0.0.1:8443", "lar1_test_token", "hearth")

    @Test
    fun sessionId_persistedAndReused() = runBlocking {
        val prefs = FakeSharedPreferences()
        var createCount = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createCount++
                return JSONObject().put("id", "sess-$createCount")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("Echo: $text", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        // Turn 1: No session exists -> should create session and persist
        var result1 = ""
        chatClient.streamChat(
            message = "first turn",
            onDelta = {},
            onDone = { result1 = it },
            onError = { fail("Unexpected error: $it") }
        )

        assertEquals("Echo: first turn", result1)
        assertEquals(1, createCount)
        assertEquals("sess-1", prefs.getString("hearth_session_id", null))

        // Turn 2: Session exists -> should reuse session without calling createSession
        var result2 = ""
        chatClient.streamChat(
            message = "second turn",
            onDelta = {},
            onDone = { result2 = it },
            onError = { fail("Unexpected error: $it") }
        )

        assertEquals("Echo: second turn", result2)
        assertEquals(1, createCount) // Still 1, not recreated
        assertEquals("sess-1", prefs.getString("hearth_session_id", null))
    }

    @Test
    fun sessionId_concurrentCreationShared() = runBlocking {
        val prefs = FakeSharedPreferences()
        var createCount = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                kotlinx.coroutines.delay(50)
                createCount++
                return JSONObject().put("id", "sess-shared")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("Echo: $text", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        val j1 = async {
            chatClient.streamChat("first", onDelta = {}, onDone = {}, onError = { fail(it) })
        }
        val j2 = async {
            chatClient.streamChat("second", onDelta = {}, onDone = {}, onError = { fail(it) })
        }
        j1.await()
        j2.await()

        assertEquals(1, createCount)
        assertEquals("sess-shared", prefs.getString("hearth_session_id", null))
    }

    @Test
    fun sessionId_recreateOnceOn404Exception() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "stale-session").apply()

        var createCount = 0
        var turnsAttempted = 0
        val usedSessionIds = mutableListOf<String>()

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createCount++
                return JSONObject().put("id", "fresh-session-$createCount")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                turnsAttempted++
                usedSessionIds.add(id)
                if (id == "stale-session") {
                    throw IOException("turns returned 404")
                }
                onEvent(HearthEvent.Delta("Recovered: $text", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var completedText = ""
        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { completedText = it },
            onError = { fail("Should have recovered from 404 but got error: $it") }
        )

        assertEquals("Recovered: hello", completedText)
        assertEquals(2, turnsAttempted)
        assertEquals(listOf("stale-session", "fresh-session-1"), usedSessionIds)
        assertEquals(1, createCount)
        assertEquals("fresh-session-1", prefs.getString("hearth_session_id", null))
    }

    @Test
    fun sessionId_recreateOnceOnSessionErrorEvent() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "expired-session").apply()

        var createCount = 0
        var turnsAttempted = 0
        val usedSessionIds = mutableListOf<String>()

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createCount++
                return JSONObject().put("id", "fresh-session-$createCount")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                turnsAttempted++
                usedSessionIds.add(id)
                if (id == "expired-session") {
                    onEvent(HearthEvent.Error("session expired-session not found", 1))
                } else {
                    onEvent(HearthEvent.Delta("OK: $text", 1))
                    onEvent(HearthEvent.TurnDone(2, JSONObject()))
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var completedText = ""
        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { completedText = it },
            onError = { fail("Should have recovered from session error event: $it") }
        )

        assertEquals("OK: hello", completedText)
        assertEquals(2, turnsAttempted)
        assertEquals(listOf("expired-session", "fresh-session-1"), usedSessionIds)
        assertEquals(1, createCount)
        assertEquals("fresh-session-1", prefs.getString("hearth_session_id", null))
    }

    @Test
    fun sessionId_neverLoopsIfRetryAlsoFails() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "bad-session").apply()

        var createCount = 0
        var turnsAttempted = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createCount++
                return JSONObject().put("id", "another-bad-session-$createCount")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                turnsAttempted++
                // Both attempts fail with 404
                throw IOException("turns returned 404")
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var errorReceived: String? = null
        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { fail("Turn should not succeed") },
            onError = { errorReceived = it }
        )

        assertEquals(2, turnsAttempted) // Attempt 0 + Attempt 1 retry, then STOP
        assertEquals(1, createCount)
        assertNotNull(errorReceived)
        assertEquals("Hearth session not found.", errorReceived)
    }

    @Test
    fun eventMapping_deltaAndTurnDone() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s1").apply()

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("The ", 1))
                onEvent(HearthEvent.Delta("quick ", 2))
                onEvent(HearthEvent.Delta("brown fox", 3))
                onEvent(HearthEvent.TurnDone(4, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        val deltas = mutableListOf<String>()
        var finalAccumulated = ""

        chatClient.streamChat(
            message = "run",
            onDelta = { deltas.add(it) },
            onDone = { finalAccumulated = it },
            onError = { fail("Unexpected error: $it") }
        )

        assertEquals(listOf("The ", "quick ", "brown fox"), deltas)
        assertEquals("The quick brown fox", finalAccumulated)
    }

    @Test
    fun eventMapping_toolsIgnoredForDisplay() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s1").apply()

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.ToolStart("search", 1, JSONObject()))
                onEvent(HearthEvent.ToolDone("search", 2, JSONObject()))
                onEvent(HearthEvent.Delta("Answer", 3))
                onEvent(HearthEvent.TurnDone(4, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        val deltas = mutableListOf<String>()
        var doneText = ""

        chatClient.streamChat(
            message = "query",
            onDelta = { deltas.add(it) },
            onDone = { doneText = it },
            onError = { fail("Unexpected error") }
        )

        assertEquals(listOf("Answer"), deltas)
        assertEquals("Answer", doneText)
    }

    @Test
    fun eventMapping_approvalRequestMidTurn() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s1").apply()

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("Working on it...", 1))
                onEvent(HearthEvent.ApprovalRequest(2, JSONObject()))
                onEvent(HearthEvent.Delta("Completed action.", 3))
                onEvent(HearthEvent.TurnDone(4, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        val deltas = mutableListOf<String>()
        val events = mutableListOf<HearthEvent>()
        var finalTurn = ""

        chatClient.streamChat(
            message = "do action",
            onDelta = { deltas.add(it) },
            onDone = { finalTurn = it },
            onError = { fail("Unexpected error") },
            onTurnEvent = { events.add(it) }
        )

        // The approval wait is a status, not assistant text: it must never be injected
        // into the reply (it would be counted as a received token, which disables the
        // dropped-turn recovery, and it would stay in the saved message forever).
        assertEquals(listOf("Working on it...", "Completed action."), deltas)
        assertEquals("Working on it...Completed action.", finalTurn)
        assertFalse(finalTurn.contains("approval", ignoreCase = true))
        // ...but the UI still learns about it through the turn-event channel.
        assertTrue(events.any { it is HearthEvent.ApprovalRequest })
    }

    @Test
    fun friendlyErrorMessage_sanitizesRawErrors() {
        assertEquals(
            "Hearth session not found.",
            HearthChatClient.friendlyErrorMessage("turns returned 404")
        )
        assertEquals(
            "Hearth session not found.",
            HearthChatClient.friendlyErrorMessage("""{"error":"session not found"}""")
        )
        assertEquals(
            "Hearth authentication failed. Please check your token in Settings.",
            HearthChatClient.friendlyErrorMessage("""{"error":"unauthorized"}""")
        )
        assertEquals(
            "Hearth server error. Please try again later.",
            HearthChatClient.friendlyErrorMessage("turns returned 500")
        )
        assertEquals(
            "Connection to hearth timed out.",
            HearthChatClient.friendlyErrorMessage("java.net.SocketTimeoutException: connect timed out")
        )
        assertEquals(
            "Could not connect to hearth. Please ensure the server is reachable.",
            HearthChatClient.friendlyErrorMessage("java.net.ConnectException: Connection refused")
        )
        assertEquals(
            "Could not resolve hearth host on the network.",
            HearthChatClient.friendlyErrorMessage("dns failed for myhost.example.ts.net")
        )
        // Ensure no private hostnames or IPs leak
        val mapped = HearthChatClient.friendlyErrorMessage("dns failed for myhost.example.ts.net")
        assertFalse(mapped.contains("myhost"))
        assertFalse(mapped.contains("tailscale"))
    }

    @Test
    fun isSessionError_detection() {
        assertTrue(HearthChatClient.isSessionError("turns returned 404", "s1"))
        assertTrue(HearthChatClient.isSessionError("no_such_session", "s1"))
        assertTrue(HearthChatClient.isSessionError("session s1 not found", "s1"))
        assertTrue(HearthChatClient.isSessionError("unknown session", "s1"))
        assertTrue(HearthChatClient.isSessionError("Session expired", "s1"))
        assertFalse(HearthChatClient.isSessionError("rate limit exceeded", "s1"))
        assertFalse(HearthChatClient.isSessionError("internal server error", "s1"))
    }

    @Test
    fun cancellation_withoutActiveAttempt_doesNotUseStoredSession() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "session-to-cancel").apply()

        var cancelCalls = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun cancel(id: String): JSONObject {
                cancelCalls++
                return JSONObject().put("cancelled", true)
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        chatClient.cancel()
        kotlinx.coroutines.delay(100)
        assertEquals(0, cancelCalls)
    }

    @Test
    fun cancellation_afterTurnStart_sendsTurnIdAndDeduplicates() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "session-1").apply()

        val turnIds = mutableListOf<String?>()
        lateinit var chatClient: HearthChatClient
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.TurnStart("turn-1"))
                chatClient.cancel()
                chatClient.cancel()
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }

            override suspend fun cancel(id: String, turnId: String?): CancelResult {
                turnIds.add(turnId)
                return CancelResult.Cancelled
            }
        }

        chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )
        chatClient.streamChat("query", onDelta = {}, onDone = {}, onError = { fail(it) })
        kotlinx.coroutines.delay(100)
        assertEquals(listOf("turn-1"), turnIds)
    }

    @Test
    fun cancellation_beforeTurnStart_sendsLegacyEmptyBody() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "session-1").apply()
        val turnIds = mutableListOf<String?>()
        lateinit var chatClient: HearthChatClient
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                chatClient.cancel()
                onEvent(HearthEvent.TurnStart("turn-1"))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }

            override suspend fun cancel(id: String, turnId: String?): CancelResult {
                turnIds.add(turnId)
                return CancelResult.Cancelled
            }
        }
        chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )
        chatClient.streamChat("query", onDelta = {}, onDone = {}, onError = { fail(it) })
        kotlinx.coroutines.delay(100)
        assertEquals(listOf(null), turnIds)
    }

    @Test
    fun turnStartEvent_parsesOnlyNonBlankIds() {
        val client = LarariumClient(endpoint)
        val m = client.javaClass.getDeclaredMethod("parseHearthEvent", String::class.java, String::class.java)
        m.isAccessible = true

        val start = m.invoke(client, "turn_start", "{\"turn_id\":\"t1\"}") as HearthEvent
        assertEquals(HearthEvent.TurnStart("t1"), start)
        assertNull(m.invoke(client, "turn_start", "{\"turn_id\":\" \"}"))
        assertNull(m.invoke(client, "turn_start", "{}"))
    }

    @Test
    fun notPaired_returnsFriendlyError() = runBlocking {
        val prefs = FakeSharedPreferences()
        val chatClient = HearthChatClient(
            endpointProvider = { null }, // Not paired
            prefs = prefs
        )

        var errorMsg: String? = null
        chatClient.streamChat(
            message = "test",
            onDelta = {},
            onDone = {},
            onError = { errorMsg = it }
        )

        assertEquals("Not paired with your hearth yet — use Pair hearth in Settings", errorMsg)
    }

    @Test
    fun malformedEvents_tolerance() {
        // Test SSE parser tolerance via LarariumClient
        val client = LarariumClient(endpoint)
        val m = client.javaClass.getDeclaredMethod(
            "parseSseStream",
            java.io.InputStream::class.java,
            Function1::class.java,
        )
        m.isAccessible = true

        fun parse(inputStr: String): List<HearthEvent> {
            val list = mutableListOf<HearthEvent>()
            m.invoke(client, inputStr.byteInputStream(Charsets.UTF_8), { evt: HearthEvent -> list.add(evt) })
            return list
        }

        // 1. Unknown event type -> ignored
        val unknown = "event: ping\ndata: {\"val\":1}\n\nevent: turn_done\ndata: {}\n\n"
        val eventsUnknown = parse(unknown)
        assertEquals(1, eventsUnknown.size)
        assertTrue(eventsUnknown[0] is HearthEvent.TurnDone)

        // 2. Malformed JSON -> does not crash, fallback empty JSON
        val malformedJson = "event: delta\ndata: not-valid-json\n\nevent: turn_done\ndata: {}\n\n"
        val eventsMalformed = parse(malformedJson)
        assertEquals(2, eventsMalformed.size)
        assertTrue(eventsMalformed[0] is HearthEvent.Delta)
        assertEquals("", (eventsMalformed[0] as HearthEvent.Delta).text)

        // 3. Delta missing text field
        val missingText = "event: delta\ndata: {\"seq\":1}\n\nevent: turn_done\ndata: {}\n\n"
        val eventsMissingText = parse(missingText)
        assertEquals(2, eventsMissingText.size)
        assertEquals("", (eventsMissingText[0] as HearthEvent.Delta).text)

        // 4. Error event missing error field -> falls back to "unknown error"
        val emptyError = "event: error\ndata: {\"seq\":1}\n\n"
        val eventsEmptyError = parse(emptyError)
        assertEquals(1, eventsEmptyError.size)
        assertEquals("unknown error", (eventsEmptyError[0] as HearthEvent.Error).message)

        // 5. FriendlyErrorMessage handles malformed and empty strings safely
        assertEquals("Hearth request failed.", HearthChatClient.friendlyErrorMessage(""))
        assertEquals("Hearth request failed.", HearthChatClient.friendlyErrorMessage("   "))
        assertEquals("Hearth request failed. Please check your connection and pairing.", HearthChatClient.friendlyErrorMessage("{not a valid json"))
    }

    // -----------------------------------------------------------------------
    // Fake SharedPreferences implementation for pure JVM tests
    // -----------------------------------------------------------------------

    private class FakeSharedPreferences : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            map[key]?.toString() ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int =
            (map[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String?, defValue: Long): Long =
            (map[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            (map[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        inner class EditorImpl : SharedPreferences.Editor {
            private val temp = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clear = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                key?.let { temp[it] = value }
                return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                key?.let { temp[it] = values }
                return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                key?.let { temp[it] = value }
                return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                key?.let { temp[it] = value }
                return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                key?.let { temp[it] = value }
                return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                key?.let { temp[it] = value }
                return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                key?.let { removed.add(it) }
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                clear = true
                return this
            }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clear) map.clear()
                removed.forEach { map.remove(it) }
                map.putAll(temp)
                temp.clear()
                removed.clear()
                clear = false
            }
        }
    }

    @Test
    fun clearSession_dropsStoredSessionId_soNewChatIsFreshOnHearth() = runBlocking {
        val prefs = FakeSharedPreferences()
        var createCount = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createCount++
                return JSONObject().put("id", "sess-$createCount")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("ok", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        chatClient.streamChat(
            message = "first",
            onDelta = {},
            onDone = {},
            onError = { fail("Unexpected error: $it") }
        )
        assertEquals("sess-1", prefs.getString("hearth_session_id", null))

        // "New chat": the stored hearth session must not survive the clear,
        // or the model keeps remembering the cleared conversation.
        chatClient.clearSession()
        assertNull(prefs.getString("hearth_session_id", null))

        chatClient.streamChat(
            message = "second",
            onDelta = {},
            onDone = {},
            onError = { fail("Unexpected error: $it") }
        )
        assertEquals(2, createCount)
        assertEquals("sess-2", prefs.getString("hearth_session_id", null))
    }

    // -----------------------------------------------------------------------
    // Dropped turn recovery & createSession retry tests (RC1 / RC2)
    // -----------------------------------------------------------------------

    @Test
    fun recoverDroppedTurn_streamCleanEof_recoversAssistantReply() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-eof-recover").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // Returns cleanly with NO terminal event
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    put("in_flight", false)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "hello hearth")
                            put("seq", 1)
                            put("ts", Instant.now().toString())
                        })
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "assistant")
                            put("text", "recovered reply")
                            put("seq", 2)
                            put("ts", Instant.now().toString())
                        })
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var doneText = ""
        var errorCount = 0

        chatClient.streamChat(
            message = "hello hearth",
            onDelta = {},
            onDone = {
                doneCount++
                doneText = it
            },
            onError = { errorCount++ }
        )

        assertEquals(1, eventsCalled)
        assertEquals(1, doneCount)
        assertEquals("recovered reply", doneText)
        assertEquals(0, errorCount)
        assertEquals(2, chatClient.lastTurnSeq)
    }

    @Test
    fun recoverDroppedTurn_inFlightThenCommitted_deliversRecoveredAnswer() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-eof-recover").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // Stream dies cleanly with no terminal event, mid-turn.
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    // First probe: still in flight (reply not committed yet).
                    // Second probe: committed — the hearth finished despite
                    // the dead wire.
                    put("in_flight", eventsCalled < 2)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "tell me about this repo")
                            put("seq", 1)
                            put("ts", Instant.now().toString())
                        })
                        if (eventsCalled >= 2) {
                            put(JSONObject().apply {
                                put("t", "msg")
                                put("role", "assistant")
                                put("text", "Full committed answer.")
                                put("seq", 2)
                            put("ts", Instant.now().toString())
                            })
                        }
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient },
            recoveryBackoffMs = longArrayOf(0, 0, 0, 0)
        )

        var recovered: String? = null
        var errorText = ""

        chatClient.streamChat(
            message = "tell me about this repo",
            onDelta = {},
            onDone = { recovered = it },
            onError = { errorText = it }
        )

        assertEquals(2, eventsCalled)
        assertEquals("Full committed answer.", recovered)
        assertEquals("", errorText)
        // The watch cursor hook relies on this: recovery must record the
        // committed msg's seq, not the delta it never got.
        assertEquals(2, chatClient.lastTurnSeq)
    }

    @Test
    fun recoverDroppedTurn_streamCleanEof_inFlightTrue_emitsStillAnsweringHint() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-eof-inflight").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // Returns cleanly with NO terminal event
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    put("in_flight", true)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "hello hearth")
                            put("seq", 1)
                        })
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient },
            recoveryBackoffMs = longArrayOf(0, 0, 0, 0)
        )

        var doneCount = 0
        var errorCount = 0
        var errorText = ""

        chatClient.streamChat(
            message = "hello hearth",
            onDelta = {},
            onDone = { doneCount++ },
            onError = {
                errorCount++
                errorText = it
            }
        )

        // Turn stayed in flight across the whole bounded schedule:
        // 1 initial probe + 4 zero-delay retries, then degrade to the hint.
        assertEquals(5, eventsCalled)
        assertEquals(0, doneCount)
        assertEquals(1, errorCount)
        assertEquals(HearthChatClient.STILL_ANSWERING_HINT, errorText)
    }

    @Test
    fun recoverDroppedTurn_streamCleanEof_inFlightFalse_emitsReplyLostHint() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-eof-lost").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // Returns cleanly with NO terminal event
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    put("in_flight", false)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "hello hearth")
                            put("seq", 1)
                        })
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var errorCount = 0
        var errorText = ""

        chatClient.streamChat(
            message = "hello hearth",
            onDelta = {},
            onDone = { doneCount++ },
            onError = {
                errorCount++
                errorText = it
            }
        )

        assertEquals(1, eventsCalled)
        assertEquals(0, doneCount)
        assertEquals(1, errorCount)
        assertEquals(HearthChatClient.REPLY_LOST_HINT, errorText)
    }

    @Test
    fun recoverDroppedTurn_streamIoException_recoversAssistantReply() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-ioe-recover").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                throw IOException("unexpected end of stream")
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    put("in_flight", false)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "test query")
                            put("seq", 1)
                            put("ts", Instant.now().toString())
                        })
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "assistant")
                            put("text", "qa recovered reply")
                            put("seq", 2)
                            put("ts", Instant.now().toString())
                        })
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var doneText = ""
        var errorCount = 0

        chatClient.streamChat(
            message = "test query",
            onDelta = {},
            onDone = {
                doneCount++
                doneText = it
            },
            onError = {
                errorCount++
                fail("Expected onDone recovery but got onError: $it")
            }
        )

        assertEquals(1, eventsCalled)
        assertEquals(1, doneCount)
        assertEquals("qa recovered reply", doneText)
        assertEquals(0, errorCount)
        assertEquals(2, chatClient.lastTurnSeq)
    }

    @Test
    fun recoverDroppedTurn_recoveryGetThrows_preservesFriendlyErrorMessage() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-get-fails").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                throw IOException("unexpected end of stream")
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                throw IOException("events request failed")
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var errorCount = 0
        var errorText = ""

        chatClient.streamChat(
            message = "test query",
            onDelta = {},
            onDone = { doneCount++ },
            onError = {
                errorCount++
                errorText = it
            }
        )

        assertEquals(1, eventsCalled)
        assertEquals(0, doneCount)
        assertEquals(1, errorCount)
        assertEquals(HearthChatClient.friendlyErrorMessage("unexpected end of stream"), errorText)
    }

    @Test
    fun createNewSession_retriesOnceOnIOException_thenSucceeds() = runBlocking {
        val prefs = FakeSharedPreferences()
        var createAttempts = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createAttempts++
                if (createAttempts == 1) {
                    throw IOException("intermittent connection reset")
                }
                return JSONObject().put("id", "sess-after-retry")
            }

            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("success on $id", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneText = ""
        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { doneText = it },
            onError = { fail("Unexpected error: $it") }
        )

        assertEquals(2, createAttempts)
        assertEquals("success on sess-after-retry", doneText)
        assertEquals("sess-after-retry", prefs.getString("hearth_session_id", null))
    }

    @Test
    fun createNewSession_failsTwiceOnIOException_propagatesToOnError() = runBlocking {
        val prefs = FakeSharedPreferences()
        var createAttempts = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun createSession(title: String?): JSONObject {
                createAttempts++
                throw IOException("connection reset attempt $createAttempts")
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var errorCount = 0
        var errorText = ""

        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { doneCount++ },
            onError = {
                errorCount++
                errorText = it
            }
        )

        assertEquals(2, createAttempts)
        assertEquals(0, doneCount)
        assertEquals(1, errorCount)
        assertTrue(errorText.isNotEmpty())
    }

    @Test
    fun happyPath_turnDoneTerminal_provesEventsNeverCalled() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-happy").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                onEvent(HearthEvent.Delta("Happy answer", 1))
                onEvent(HearthEvent.TurnDone(2, JSONObject()))
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().put("events", JSONArray())
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var doneText = ""

        chatClient.streamChat(
            message = "happy message",
            onDelta = {},
            onDone = {
                doneCount++
                doneText = it
            },
            onError = { fail("Unexpected error: $it") }
        )

        assertEquals(0, eventsCalled)
        assertEquals(1, doneCount)
        assertEquals("Happy answer", doneText)
    }

    @Test
    fun recoverDroppedTurn_emptyAssistantText_treatedAsNoReply() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-empty-assistant").apply()

        var eventsCalled = 0
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // stream ends with no terminal event
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                eventsCalled++
                return JSONObject().apply {
                    put("in_flight", false)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "hello")
                            put("seq", 1)
                        })
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "assistant")
                            put("text", "") // empty assistant text
                            put("error", "server error")
                            put("seq", 2)
                        })
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )

        var doneCount = 0
        var errorCount = 0
        var errorText = ""

        chatClient.streamChat(
            message = "hello",
            onDelta = {},
            onDone = { doneCount++ },
            onError = {
                errorCount++
                errorText = it
            }
        )

        assertEquals(1, eventsCalled)
        assertEquals(0, doneCount)
        assertEquals(1, errorCount)
        assertEquals(HearthChatClient.REPLY_LOST_HINT, errorText)
    }

    @Test
    fun waitForTurnCommit_pollsUntilCommittedAndReturnsReply() = runBlocking {
        val prefs = FakeSharedPreferences()
        var polls = 0

        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun events(id: String, afterSeq: Int): JSONObject {
                polls++
                return JSONObject().apply {
                    put("in_flight", polls < 3)
                    put("events", JSONArray().apply {
                        put(JSONObject().apply {
                            put("t", "msg")
                            put("role", "user")
                            put("text", "cold start question")
                            put("seq", 1)
                        })
                        if (polls >= 3) {
                            put(JSONObject().apply {
                                put("t", "msg")
                                put("role", "assistant")
                                put("text", "committed after cold start")
                                put("seq", 2)
                            })
                        }
                    })
                }
            }
        }

        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient },
            recoveryBackoffMs = longArrayOf(0, 0, 0, 0)
        )

        val committed = chatClient.waitForTurnCommit(fakeClient, "sess-cold", 150_000L)
        assertEquals("committed after cold start", committed)
        assertEquals(3, polls)
        assertEquals(2, chatClient.lastTurnSeq)
    }

    // --- #182: a dropped-turn recovery must match THIS attempt, not an earlier identical message ---

    private fun recoveryLog(vararg msgs: Triple<String, String, Instant>): JSONObject =
        JSONObject().apply {
            put("in_flight", false)
            put("events", JSONArray().apply {
                msgs.forEachIndexed { i, (role, text, ts) ->
                    put(JSONObject().apply {
                        put("t", "msg")
                        put("role", role)
                        put("text", text)
                        put("seq", i + 1)
                        put("ts", ts.toString())
                    })
                }
            })
        }

    private fun streamWithLog(log: JSONObject, message: String): Triple<List<String>, List<String>, Int> = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("hearth_session_id", "s-identical").apply()
        val fakeClient = object : LarariumClient(endpoint) {
            override suspend fun streamTurn(
                id: String,
                text: String,
                approval: JSONObject?,
                onEvent: (HearthEvent) -> Unit
            ) {
                // The stream ends cleanly with NO terminal event: the client must recover.
            }

            override suspend fun events(id: String, afterSeq: Int): JSONObject = log
        }
        val chatClient = HearthChatClient(
            endpointProvider = { endpoint },
            prefs = prefs,
            clientFactory = { fakeClient }
        )
        val done = mutableListOf<String>()
        val errors = mutableListOf<String>()
        chatClient.streamChat(
            message = message,
            onDelta = {},
            onDone = { done.add(it) },
            onError = { errors.add(it) }
        )
        Triple(done.toList(), errors.toList(), chatClient.lastTurnSeq ?: -1)
    }

    @Test
    fun recoverDroppedTurn_identicalEarlierAnsweredMessage_isNotAdoptedAsThisAttemptsReply() {
        val tenMinutesAgo = Instant.now().minusSeconds(600)
        val log = recoveryLog(
            Triple("user", "use echo tool to say hello", tenMinutesAgo),
            Triple("assistant", "first answer", tenMinutesAgo.plusSeconds(2)),
        )

        val (done, errors, _) = streamWithLog(log, "use echo tool to say hello")

        assertTrue("the earlier turn's reply must not be delivered: $done", done.isEmpty())
        assertEquals("the attempt is reported as lost, visibly", 1, errors.size)
    }

    @Test
    fun recoverDroppedTurn_identicalMessage_recoversThisAttemptsOwnReply() {
        val tenMinutesAgo = Instant.now().minusSeconds(600)
        val now = Instant.now()
        val log = recoveryLog(
            Triple("user", "continue", tenMinutesAgo),
            Triple("assistant", "first answer", tenMinutesAgo.plusSeconds(2)),
            Triple("user", "continue", now),
            Triple("assistant", "second answer", now.plusSeconds(3)),
        )

        val (done, errors, seq) = streamWithLog(log, "continue")

        assertEquals(listOf("second answer"), done)
        assertTrue(errors.isEmpty())
        assertEquals(4, seq)
    }

    @Test
    fun recoverDroppedTurn_replyWithoutTimestamp_isNotRecovered() {
        val log = JSONObject().apply {
            put("in_flight", false)
            put("events", JSONArray().apply {
                put(JSONObject().apply { put("t", "msg"); put("role", "user"); put("text", "hi"); put("seq", 1) })
                put(JSONObject().apply { put("t", "msg"); put("role", "assistant"); put("text", "old"); put("seq", 2) })
            })
        }

        val (done, errors, _) = streamWithLog(log, "hi")

        assertTrue("an entry that cannot be tied to this attempt must not be adopted: $done", done.isEmpty())
        assertEquals(1, errors.size)
    }
}
