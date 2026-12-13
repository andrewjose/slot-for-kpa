package fyi.slot.konkr.saves.cloud

import org.json.JSONObject

/**
 * An optional preset for a PERSONAL build: `assets/personal/cloud.json` with
 * `{"url": "https://host.tailnet.ts.net", "user": "...", "deviceName": "optional", "password": "optional"}`.
 * The optional password exists only because a personal APK is never published; the published
 * build has no such asset. [toString] hides the password.
 */
data class CloudPreset(
    val url: String,
    val user: String,
    val deviceName: String = "",
    val password: String = "",
) {
    override fun toString() = "CloudPreset(url=$url, user=$user, deviceName=$deviceName, password=${if (password.isEmpty()) "" else "***"})"

    companion object {
        const val ASSET = "personal/cloud.json"

        /**
         * Parses [json]; null for anything unusable: not JSON, a missing/blank url or user,
         * or an address that fails the app's own check (https, or http only to this device).
         * Unknown keys are ignored. Nothing is logged here.
         */
        fun parse(json: String?): CloudPreset? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                val url = o.optString("url", "").trim().trimEnd('/')
                val user = o.optString("user", "").trim()
                val device = o.optString("deviceName", "").trim()
                if (url.isEmpty() || user.isEmpty()) return null
                if (!urlAllowed(url)) return null
                CloudPreset(url, user, device, o.optString("password", ""))
            } catch (e: Exception) {
                null
            }
        }

        /** The same rule as the address field (WebDavClient.checkUrl): https, or http only to this device. */
        internal fun urlAllowed(url: String): Boolean = WebDavClient.checkUrl(url) == null
    }
}
