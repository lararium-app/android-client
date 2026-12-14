package app.lararium.hearth.devices

import app.lararium.hearth.Endpoint
import app.lararium.hearth.HttpResponse
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DevicesClientTest {

    private val endpoint = Endpoint("https://hearth.example.com/", "tok_abc", "hearth")

    // Shape taken from hearthd's GET /v1/devices (DeviceCard rows under "devices").
    private val listBody = """
        {"devices":[
          {"device_id":"pixel-1","display_name":"Pixel One","state":"read+act","reason":"","rails":[],"last_seen":"2026-12-09T13:51:53Z","registered_at":"2026-12-09T13:50:00Z"},
          {"device_id":"tablet","display_name":"","state":"offline","reason":"","rails":[],"last_seen":null,"registered_at":"2026-12-08T12:00:00Z"}
        ]}
    """.trimIndent()

    @Test
    fun list_sendsBearerToGetDevices_andParsesRows() = runTest {
        var seenUrl = ""
        var seenAuth = ""
        val client = DevicesClient(
            endpoint,
            httpGet = { url, headers ->
                seenUrl = url
                seenAuth = headers["Authorization"].orEmpty()
                HttpResponse(200, listBody)
            },
        )

        val result = client.list()

        assertEquals("https://hearth.example.com/v1/devices", seenUrl)
        assertEquals("Bearer tok_abc", seenAuth)
        assertEquals(
            DeviceListResult.Ok(
                listOf(HearthDevice("pixel-1", "Pixel One"), HearthDevice("tablet", "tablet")),
            ),
            result,
        )
    }

    @Test
    fun list_nonOkStatus_isFailedWithThatStatus() = runTest {
        val client = DevicesClient(endpoint, httpGet = { _, _ -> HttpResponse(401, """{"error":"unauthorized"}""") })
        assertEquals(DeviceListResult.Failed(401), client.list())
    }

    @Test
    fun list_unreadableBody_isFailed_notACrash() = runTest {
        val client = DevicesClient(endpoint, httpGet = { _, _ -> HttpResponse(200, "<html>proxy error</html>") })
        assertEquals(DeviceListResult.Failed(200), client.list())
    }

    @Test
    fun list_networkError_isFailedWithStatusZero() = runTest {
        val client = DevicesClient(endpoint, httpGet = { _, _ -> throw IOException("unreachable") })
        assertEquals(DeviceListResult.Failed(0), client.list())
    }

    @Test
    fun list_skipsRowsWithoutAnId() = runTest {
        val body = """{"devices":[{"device_id":"","display_name":"x"},{"display_name":"y"},{"device_id":"ok","display_name":"Ok"}]}"""
        val client = DevicesClient(endpoint, httpGet = { _, _ -> HttpResponse(200, body) })
        assertEquals(DeviceListResult.Ok(listOf(HearthDevice("ok", "Ok"))), client.list())
    }

    @Test
    fun forget_deletesThatDeviceWithBearer() = runTest {
        var seenUrl = ""
        var seenAuth = ""
        val client = DevicesClient(
            endpoint,
            httpDelete = { url, headers ->
                seenUrl = url
                seenAuth = headers["Authorization"].orEmpty()
                HttpResponse(204, "")
            },
        )

        assertEquals(ForgetOutcome.REMOVED, client.forget("pixel-1"))
        assertEquals("https://hearth.example.com/v1/devices/pixel-1", seenUrl)
        assertEquals("Bearer tok_abc", seenAuth)
    }

    @Test
    fun forget_encodesTheIdInThePath() = runTest {
        var seenUrl = ""
        val client = DevicesClient(endpoint, httpDelete = { url, _ -> seenUrl = url; HttpResponse(204, "") })
        client.forget("a b/../c")
        assertTrue("id must not be able to alter the path: $seenUrl", seenUrl.endsWith("/v1/devices/a%20b%2F..%2Fc"))
    }

    @Test
    fun forget_mapsStatuses() = runTest {
        fun outcome(status: Int) = DevicesClient(endpoint, httpDelete = { _, _ -> HttpResponse(status, "") })

        assertEquals(ForgetOutcome.REMOVED, outcome(204).forget("d"))
        assertEquals(ForgetOutcome.ALREADY_GONE, outcome(404).forget("d"))
        assertEquals(ForgetOutcome.UNAUTHORIZED, outcome(401).forget("d"))
        assertEquals(ForgetOutcome.UNAUTHORIZED, outcome(403).forget("d"))
        assertEquals(ForgetOutcome.FAILED, outcome(500).forget("d"))
        assertEquals(ForgetOutcome.FAILED, outcome(503).forget("d"))
        assertEquals(ForgetOutcome.FAILED, outcome(200).forget("d"))
    }

    @Test
    fun forget_networkError_isFailed() = runTest {
        val client = DevicesClient(endpoint, httpDelete = { _, _ -> throw IOException("reset") })
        assertEquals(ForgetOutcome.FAILED, client.forget("d"))
    }
}
