package app.lararium.hearth

import java.net.URI

/**
 * One hearth: the user's own Lararium endpoint + the token door.
 *
 * Trust rule: tokens may only travel over TLS. Loopback and RFC1918/tailnet
 * addresses may use http (LAN is the user's own wire); everything else must be
 * https.
 */
data class Endpoint(val baseUrl: String, val token: String, val name: String) {
    val isLocal: Boolean
        get() {
            val host = URI(baseUrl).host ?: return false
            return host == "localhost" || host == "::1" || EndpointPolicy.isPrivateV4(host)
        }
}

object EndpointPolicy {
    /** null = acceptable; otherwise a human-readable reason to reject. */
    fun rejectReason(url: String): String? {
        val uri = try { URI(url) } catch (e: Exception) { return "not a valid URL" }
        return when {
            uri.host.isNullOrBlank() -> "missing host"
            uri.scheme == "https" -> null
            uri.scheme == "http" -> {
                val h = uri.host
                if (h == "localhost" || h == "::1" || isPrivateV4(h)) null
                else "cleartext http is only allowed on LAN/tailnet hosts; use https"
            }
            else -> "unsupported scheme ${uri.scheme}"
        }
    }

    /** RFC1918, loopback, CGNAT and tailnet (100.64.0.0/10) ranges. */
    fun isPrivateV4(h: String): Boolean {
        val o = h.split(".").mapOrNull4() ?: return false
        return when {
            o[0] == 10 -> true
            o[0] == 127 -> true // loopback; mirrors isLoopbackAddress in the socket check
            o[0] == 172 && o[1] in 16..31 -> true
            o[0] == 192 && o[1] == 168 -> true
            o[0] == 100 && o[1] in 64..127 -> true // tailnet/CGNAT
            else -> false
        }
    }

    private fun List<String>.mapOrNull4(): List<Int>? =
        if (size != 4) null else map { it.toIntOrNull() ?: return null }

    /**
     * Checks whether a fallback endpoint satisfies the security scheme policy (finding L-20).
     * Law: fallback endpoints must satisfy the same scheme policy as primary:
     * - Reuses LinkPolicy from H9 (http/https only with valid authority)
     * - Enforces EndpointPolicy (https anywhere; http only on localhost, ::1, or private LAN/tailnet)
     * - Rejects public cleartext http with a specific reason.
     */
    fun rejectFallbackReason(url: String): String? {
        if (!app.lararium.util.LinkPolicy.isSafeExternal(url)) {
            return "fallback URL rejected by LinkPolicy: scheme must be http(s) with host"
        }
        return rejectReason(url)
    }

    /**
     * Verifies if a fallback endpoint is permitted.
     * Rejects insecure fallback endpoints and logs or reports the reason.
     */
    fun isAllowedFallback(url: String, onReject: ((String) -> Unit)? = null): Boolean {
        val reason = rejectFallbackReason(url)
        if (reason != null) {
            val msg = "Rejected fallback endpoint ($reason): $url"
            onReject?.invoke(msg)
            return false
        }
        return true
    }
}

/** Parses the hearthd pairing deep link: lararium://pair?host=URL&token=TOKEN[&name=N] */
object PairingLink {
    // Token must match lar0_… or lar1_… followed by URL-safe chars only.
    private val TOKEN_RE = Regex("^lar[01]_[A-Za-z0-9_\\-]+$")

    // Any C0/C1 control character.
    private val CONTROL_RE = Regex("[\\x00-\\x1f\\x7f-\\x9f]")

    private val PAIR1_CODE_RE = Regex("^(?i:pair1_)[0-9A-Za-z]{20}$")

    fun hasPair1Prefix(raw: String): Boolean =
        raw.trim().startsWith("pair1_", ignoreCase = true)

    fun isPair1Code(raw: String): Boolean = PAIR1_CODE_RE.matches(raw.trim())

    fun normalizePair1Code(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("pair1_", ignoreCase = true)) {
            "pair1_" + trimmed.substring(6)
        } else {
            trimmed
        }
    }

    private val DEV1_CODE_RE = Regex("^(?i:dev1_)[0-9A-Za-z]{20}$")

    fun hasDev1Prefix(raw: String): Boolean =
        raw.trim().startsWith("dev1_", ignoreCase = true)

    fun isDev1Code(raw: String): Boolean = DEV1_CODE_RE.matches(raw.trim())

    fun normalizeDev1Code(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("dev1_", ignoreCase = true)) {
            "dev1_" + trimmed.substring(5)
        } else {
            trimmed
        }
    }

    fun parse(link: String): Pair<Endpoint, String?>? {
        if (!link.startsWith("lararium://pair?")) return null
        val q = link.substringAfter('?').split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i < 0) null else it.substring(0, i) to
                java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
        val host = q["host"] ?: return null
        val token = q["token"] ?: return null

        // Enforce token format — fail closed.
        if (!TOKEN_RE.matches(token)) return null

        EndpointPolicy.rejectReason(host)?.let { return null }

        val name = q["name"]?.also { n ->
            // Reject names with control characters.
            if (CONTROL_RE.containsMatchIn(n)) return null
        } ?: java.net.URI(host).host ?: "hearth"

        return Endpoint(host.trimEnd('/'), token, name) to null
    }

    /**
     * Parses the web-dashboard link hearthd prints on first boot and from
     * `hearthd token create`: `scheme://host[:port]/#<token>` (issue #160).
     *
     * Only for the manual paste field — the QR / deep-link intake keeps using [parse] —
     * and fail-closed exactly like it: the token must match [TOKEN_RE] and the endpoint
     * must pass [EndpointPolicy] (https anywhere; cleartext http only on LAN/tailnet).
     * Anything unexpected (user-info, a path or query, a missing fragment) is rejected
     * rather than guessed at.
     */
    fun parseDashboardLink(link: String): Pair<Endpoint, String?>? {
        val trimmed = link.trim()
        if (trimmed.isEmpty() || CONTROL_RE.containsMatchIn(trimmed)) return null
        val uri = try { java.net.URI(trimmed) } catch (_: Exception) { return null }

        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null) return null
        if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null

        val token = uri.rawFragment ?: return null
        if (!TOKEN_RE.matches(token)) return null

        val authority = if (uri.port >= 0) "${host.lowercase()}:${uri.port}" else host.lowercase()
        val base = "$scheme://$authority"
        EndpointPolicy.rejectReason(base)?.let { return null }

        return Endpoint(base, token, host) to null
    }
}
