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

    private val USERINFO = Regex("([A-Za-z][A-Za-z0-9+.-]*://)[^/\\s]+@")
    private val AUTH_HEADER = Regex(
        "(?i)(authorization\\s*[:=]\\s*[\"']?)(basic|bearer|digest)\\s+[^\\s,;\"']+")

    fun apply(text: String?, secrets: Collection<String?> = emptyList()): String {
        if (text.isNullOrEmpty()) return text.orEmpty()
        return try {
            var out: String = text
            out = USERINFO.replace(out) { it.groupValues[1] + MASK + "@" }
            out = AUTH_HEADER.replace(out) { it.groupValues[1] + it.groupValues[2] + " " + MASK }
            for (secret in expand(secrets)) out = out.replace(secret, MASK)
            out
        } catch (_: Throwable) {
            // Never throw from a logging path, and never fall back to the raw text.
            MASK
        }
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
