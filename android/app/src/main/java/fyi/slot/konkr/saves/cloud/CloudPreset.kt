package fyi.slot.konkr.saves.cloud

import org.json.JSONObject

/**
 * An optional preset for a PERSONAL build: `assets/personal/cloud.json` with
 * `{"url": "https://host.tailnet.ts.net", "user": "...", "deviceName": "optional"}`.
 * It never carries a password. The published build has no such asset.
 */
data class CloudPreset(val url: String, val user: String, val deviceName: String = "") {
    companion object {
        const val ASSET = "personal/cloud.json"

        /**
         * Parses [json]; null for anything unusable: not JSON, a missing/blank url or user,
         * or an address that fails the app's own check (https, or http only to this device).
         * Extra keys (such as a password) are ignored, never read. Nothing is logged here.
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
                CloudPreset(url, user, device)
            } catch (e: Exception) {
                null
            }
        }

        /** The same rule as the address field (WebDavClient.checkUrl): https, or http only to this device. */
        internal fun urlAllowed(url: String): Boolean = WebDavClient.checkUrl(url) == null
    }
}
