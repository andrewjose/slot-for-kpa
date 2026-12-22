package fyi.slot.konkr.saves.cloud

import java.net.URLEncoder

/**
 * Keeps cloud credentials out of text that gets logged. Pure Kotlin.
 *
 * Three layers: `scheme://user:pass@host` userinfo, `Authorization:` header
 * values (Basic or Bearer), and the exact secret strings given by the caller
 * (the password, in plain and URL-encoded form). Empty and blank secrets are
 * ignored; very short secrets are replaced everywhere they occur (no word
 * boundary), which can over-redact but never leaks.
 */
object Redact {
    const val MASK = "***"

    // The scheme is anchored by a look-behind and capped, and the userinfo is capped, so a long
    // run of scheme characters or of "x://" cannot make the scan quadratic.
    private val USERINFO = Regex("(?<![A-Za-z0-9+.-])([A-Za-z][A-Za-z0-9+.-]{0,31}://)[^/\\s]{1,512}@")
    private val AUTH_HEADER = Regex(
        "(?i)(authorization\\s*[:=]\\s*[\"']?)(basic|bearer|digest)\\s+[^\\s,;\"']+")

    /** IPv4, `[IPv6]` and the bare IPv6 Java writes after a slash (`host/fd7a::1`), with a port. */
    val IP_ADDRESS = Regex("/?\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b|\\[[0-9a-fA-F]*:[0-9a-fA-F:.]+](:\\d+)?" +
        "|/(?:(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}|" +
        "(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?::(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?)(?:%\\w+)?")

    /**
     * A line for the log: [apply] with the secrets in any case (a host typed "PC.Example" is "pc.example" in an
     * exception's message), and without IP addresses.
     */
    fun logLine(text: String?, secrets: Collection<String?> = emptyList()): String = try {
        IP_ADDRESS.replace(apply(text, secrets, ignoreCase = true), MASK)
    } catch (_: Throwable) {
        MASK
    }

    fun apply(text: String?, secrets: Collection<String?> = emptyList(), ignoreCase: Boolean = false): String {
        if (text.isNullOrEmpty()) return text.orEmpty()
        return try {
            var out: String = text
            if (out.contains("://") && out.indexOf('@') >= 0) {
                out = USERINFO.replace(out) { it.groupValues[1] + MASK + "@" }
            }
            out = AUTH_HEADER.replace(out) { it.groupValues[1] + it.groupValues[2] + " " + MASK }
            for (secret in expand(secrets)) out = out.replace(secret, MASK, ignoreCase)
            out
        } catch (_: Throwable) {
            // Never throw from a logging path, and never fall back to the raw text.
            MASK
        }
    }

    /**
     * "Class: message <- Class: message ..." for [error] and its cause chain (at most 8 links,
     * cycle-safe), every message redacted. Used by loggers that must not keep a raw throwable:
     * a cause's message can carry the password or a user:pass@ URL just like the outer one.
     */
    fun throwable(error: Throwable?, secrets: Collection<String?> = emptyList()): String {
        if (error == null) return ""
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val parts = ArrayList<String>()
        var t: Throwable? = error
        while (t != null && seen.add(t) && parts.size < 8) {
            val msg = try { t.message } catch (_: Throwable) { null }
            parts += t.javaClass.simpleName + ": " + apply(msg, secrets)
            t = try { t.cause } catch (_: Throwable) { null }
        }
        return parts.joinToString(" <- ")
    }

    /** Non-blank secrets plus their URL-encoded forms, longest first so a
     *  secret that contains another is replaced whole. */
    private fun expand(secrets: Collection<String?>): List<String> {
        val all = LinkedHashSet<String>()
        for (s in secrets) {
            if (s.isNullOrEmpty() || s.isBlank()) continue
            all.add(s)
            try {
                val enc = URLEncoder.encode(s, "UTF-8")
                if (enc.isNotEmpty()) all.add(enc)
                val encSpace = enc.replace("+", "%20")
                if (encSpace.isNotEmpty()) all.add(encSpace)
            } catch (_: Exception) {}
        }
        return all.sortedByDescending { it.length }
    }
}
