package app.lararium.hearth.devices

import app.lararium.hearth.Endpoint
import app.lararium.hearth.HttpResponse
import app.lararium.hearth.Net
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/** One paired device as reported by the hearth. */
data class HearthDevice(val id: String, val name: String)

/** Result of asking the hearth which devices are paired. */
sealed class DeviceListResult {
    data class Ok(val devices: List<HearthDevice>) : DeviceListResult()
    data class Failed(val status: Int) : DeviceListResult()
}

/** Result of asking the hearth to forget one device. */
enum class ForgetOutcome {
    /** The hearth removed the device and revoked its credential (204). */
    REMOVED,

    /** The hearth no longer knows the device (404): nothing left to remove. */
    ALREADY_GONE,

    /** The caller's own credential was rejected (401/403). */
    UNAUTHORIZED,

    /** Anything else: unreachable, server error, unexpected status. */
    FAILED,
}

/** The two hearth calls the removal needs; a seam so the logic is testable without a network. */
interface DevicesApi {
    suspend fun list(): DeviceListResult
    suspend fun forget(deviceId: String): ForgetOutcome
}

/**
 * Client for the hearthd v1 devices surface: `GET /v1/devices` and
 * `DELETE /v1/devices/<id>`, authenticated with the phone's own pairing token.
 */
class DevicesClient(
    endpoint: Endpoint,
    private val httpGet: (String, Map<String, String>) -> HttpResponse = { url, headers ->
        Net.get(url, headers)
    },
    private val httpDelete: (String, Map<String, String>) -> HttpResponse = { url, headers ->
        Net.delete(url, headers)
    },
) : DevicesApi {

    private val baseUrl: String = endpoint.baseUrl.trimEnd('/')
    private val auth: Map<String, String> = mapOf("Authorization" to "Bearer ${endpoint.token}")

    override suspend fun list(): DeviceListResult = withContext(Dispatchers.IO) {
        val resp = try {
            httpGet("$baseUrl/v1/devices", auth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext DeviceListResult.Failed(0)
        }
        if (resp.status != 200) return@withContext DeviceListResult.Failed(resp.status)
        val devices = try {
            parseDevices(resp.body)
        } catch (e: Exception) {
            return@withContext DeviceListResult.Failed(resp.status)
        }
        DeviceListResult.Ok(devices)
    }

    override suspend fun forget(deviceId: String): ForgetOutcome = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(deviceId, "UTF-8").replace("+", "%20")
        val resp = try {
            httpDelete("$baseUrl/v1/devices/$encoded", auth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext ForgetOutcome.FAILED
        }
        when (resp.status) {
            204 -> ForgetOutcome.REMOVED
            404 -> ForgetOutcome.ALREADY_GONE
            401, 403 -> ForgetOutcome.UNAUTHORIZED
            else -> ForgetOutcome.FAILED
        }
    }

    companion object {
        /** Parses the `{"devices":[{"device_id":…,"display_name":…}, …]}` body of GET /v1/devices. */
        internal fun parseDevices(body: String): List<HearthDevice> {
            val arr = JSONObject(body).getJSONArray("devices")
            return (0 until arr.length()).mapNotNull { i ->
                val row = arr.getJSONObject(i)
                val id = row.optString("device_id", "")
                if (id.isBlank()) {
                    null
                } else {
                    HearthDevice(id = id, name = row.optString("display_name", "").ifBlank { id })
                }
            }
        }
    }
}
