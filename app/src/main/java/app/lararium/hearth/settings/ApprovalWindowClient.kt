package app.lararium.hearth.settings

import app.lararium.hearth.Endpoint
import app.lararium.hearth.HttpResponse
import app.lararium.hearth.Net
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import app.lararium.hearth.settings.ApprovalWindowLogic.Fetch
import app.lararium.hearth.settings.ApprovalWindowLogic.Save

/** The two hearth calls the approval-window row needs; a seam so the logic is testable without a network. */
interface ApprovalWindowApi {
    suspend fun fetch(): Fetch
    suspend fun save(seconds: Int): Save
}

/**
 * Client for the hearthd v1 approval-window setting: `GET/PUT
 * /v1/settings/approvals` behind the ordinary bearer gate. Parsing and state
 * transitions live in [ApprovalWindowLogic]; this class only moves bytes.
 */
class ApprovalWindowClient(
    endpoint: Endpoint,
    private val httpGet: (String, Map<String, String>) -> HttpResponse = { url, headers ->
        Net.get(url, headers)
    },
    private val httpPut: (String, String, Map<String, String>) -> HttpResponse = { url, body, headers ->
        Net.put(url, body, headers)
    },
) : ApprovalWindowApi {

    private val baseUrl: String = endpoint.baseUrl.trimEnd('/')
    private val auth: Map<String, String> = mapOf("Authorization" to "Bearer ${endpoint.token}")

    override suspend fun fetch(): Fetch = withContext(Dispatchers.IO) {
        val resp = try {
            httpGet("$baseUrl/v1/settings/approvals", auth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext Fetch.Failed
        }
        if (resp.status != 200) return@withContext Fetch.Failed
        val view = ApprovalWindowLogic.parseView(resp.body)
            ?: return@withContext Fetch.Failed
        Fetch.Loaded(view)
    }

    override suspend fun save(seconds: Int): Save = withContext(Dispatchers.IO) {
        val body = JSONObject().put("approval_timeout_seconds", seconds).toString()
        val resp = try {
            httpPut("$baseUrl/v1/settings/approvals", body, auth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext Save.Failed
        }
        when (resp.status) {
            200 -> ApprovalWindowLogic.parseView(resp.body)?.let { Save.Applied(it) } ?: Save.Failed
            // The 400 body echoes the clamp ({error,min,max}); keep it so the
            // row can surface the allowed range honestly.
            400 -> Save.Rejected(ApprovalWindowLogic.parseClamp(resp.body))
            else -> Save.Failed
        }
    }
}
