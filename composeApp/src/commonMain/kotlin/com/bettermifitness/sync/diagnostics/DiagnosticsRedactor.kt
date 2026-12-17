package com.bettermifitness.sync.diagnostics

/**
 * Deny-list redaction for text that leaves the device in a diagnostics
 * bundle. The bundle is built from fields that should never contain a
 * secret (counts, statuses, metric keys), but free text rides along:
 * exception messages in the debug log and in stored sync-run errors.
 * Those messages are written by code outside this file's control, so
 * every bundle passes through here as the last step before sharing,
 * and debug-log lines are redacted again when they are captured.
 *
 * Layers, in order:
 * 1. Literal known identifiers (the signed-in account ID) are removed
 *    wherever they appear, labeled or not.
 * 2. URL query strings, fragments and userinfo are stripped; a
 *    verification link can carry a ticket in its query.
 * 3. Cookie and Authorization headers are removed to end of line,
 *    because their values contain separators a value pattern would
 *    stop at (`Cookie: a=b; c=d`, `Authorization: Bearer <token>`).
 * 4. Labeled secrets (`passToken=...`, `"password": "..."`) lose
 *    their value. The key list covers this app's credential fields
 *    (passToken, serviceToken, ssecurity, cUserId, deviceId) plus the
 *    usual token/password/cookie/session names.
 * 5. Bearer/Basic credentials, JWTs and email addresses.
 * 6. Long opaque tokens (32+ token characters with no separator):
 *    a bare serviceToken or device ID pasted into an error message.
 *    Record fingerprints (`mifit-hr-<timestamp>`) and sync-run IDs
 *    are shorter or separated, so they survive for correlation.
 *
 * This is a deny list, not a proof: a short unlabeled secret in a
 * novel format would pass. That is why the bundle only includes
 * audited fields in the first place and this runs as defense in depth.
 */
object DiagnosticsRedactor {

    const val PLACEHOLDER = "[redacted]"

    /** Shorter literals would mangle ordinary text (counts, years). */
    private const val MIN_LITERAL_LENGTH = 4

    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")

    private val HEADER_REGEX = Regex(
        """(?i)(set-cookie|cookie|authorization)(\s*[:=]\s*).+""",
    )

    private val LABELED_SECRET_REGEX = Regex(
        """(?i)(^|[^A-Za-z0-9_])("?)""" +
            """(pass_?token|service_?token|access_?token|refresh_?token|""" +
            """id_?token|auth_?token|token|api_?key|private_?key|credential|ticket|""" +
            """ssecurity|password|passwd|pwd|client_?secret|secret|""" +
            """cookie|set-cookie|authorization|auth|""" +
            """session_?id|sessionid|session|sid|""" +
            """c_?user_?id|user_?id|account_?id|device_?id|""" +
            """nonce|_sign|signature|verification_?code|code|""" +
            """email|e-mail|phone|otp)""" +
            """("?)(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;\]}]+)""",
    )

    private val AUTH_SCHEME_REGEX = Regex(
        """(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]+""",
    )

    private val JWT_REGEX = Regex(
        """eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""",
    )

    private val EMAIL_REGEX = Regex(
        """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""",
    )

    // No "=" in the charset: it would join a key to its value
    // (fingerprint=mifit-weight-<timestamp> is 35 token characters)
    // and redact ordinary log lines. A base64 value still matches on
    // its core; only the padding can remain.
    private val LONG_TOKEN_REGEX = Regex("""[A-Za-z0-9+/_-]{32,}""")

    /**
     * Returns [text] with secrets and identifiers replaced by
     * [PLACEHOLDER]. [knownIdentifiers] are literal values belonging
     * to the signed-in account (its account ID); they are used only
     * to scrub, never emitted.
     */
    fun redact(text: String, knownIdentifiers: Collection<String> = emptyList()): String {
        var out = text
        for (identifier in knownIdentifiers) {
            if (identifier.length >= MIN_LITERAL_LENGTH) {
                out = out.replace(identifier, PLACEHOLDER)
            }
        }
        out = URL_REGEX.replace(out) { match -> stripUrlSecrets(match.value) }
        out = HEADER_REGEX.replace(out) { match ->
            match.groupValues[1] + match.groupValues[2] + PLACEHOLDER
        }
        out = LABELED_SECRET_REGEX.replace(out) { match ->
            val groups = match.groupValues
            groups[1] + groups[2] + groups[3] + groups[4] + groups[5] + PLACEHOLDER
        }
        out = AUTH_SCHEME_REGEX.replace(out) { match ->
            match.groupValues[1] + " " + PLACEHOLDER
        }
        out = JWT_REGEX.replace(out, PLACEHOLDER)
        out = EMAIL_REGEX.replace(out, PLACEHOLDER)
        out = LONG_TOKEN_REGEX.replace(out, PLACEHOLDER)
        return out
    }

    /** Keeps scheme, host and path; drops userinfo, query and fragment. */
    private fun stripUrlSecrets(url: String): String {
        val schemeEnd = url.indexOf("://") + 3
        val rest = url.substring(schemeEnd)
        val pathStart = rest.indexOf('/')
        val authority = if (pathStart >= 0) rest.substring(0, pathStart) else rest
        val host = authority.substringAfterLast('@')
        val path = if (pathStart >= 0) rest.substring(pathStart) else ""
        val cleanPath = path.substringBefore('?').substringBefore('#')
        val hadQuery = path.contains('?') || path.contains('#')
        val base = url.substring(0, schemeEnd) + host + cleanPath
        return if (hadQuery) "$base?$PLACEHOLDER" else base
    }
}
