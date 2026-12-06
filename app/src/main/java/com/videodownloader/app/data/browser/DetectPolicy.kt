package com.videodownloader.app.data.browser

import android.content.Context
import org.json.JSONObject

/**
 * Ignore-host list loaded from `assets/detect_policy.json` (§3.3 rule 2).
 *
 * Entries are either exact hosts (`example.com`) or wildcard prefixes
 * (`*.doubleclick.net`), matching the host and every subdomain.
 */
class DetectPolicy private constructor(
    private val exactHosts: Set<String>,
    private val wildcardSuffixes: List<String>,
) {

    /**
     * Returns true when [host] matches any entry in the ignore list.
     * Matching is case-insensitive.
     */
    fun isIgnored(host: String): Boolean {
        val lower = host.lowercase()
        if (lower in exactHosts) return true
        return wildcardSuffixes.any { suffix ->
            lower == suffix || lower.endsWith(".$suffix")
        }
    }

    companion object {
        @Volatile
        private var instance: DetectPolicy? = null

        /**
         * Load the policy from assets once; subsequent calls return the cached instance.
         */
        fun get(context: Context): DetectPolicy {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val json = context.assets.open("detect_policy.json")
                    .bufferedReader()
                    .use { it.readText() }
                val obj = JSONObject(json)
                val arr = obj.getJSONArray("ignoreHosts")
                val exact = mutableSetOf<String>()
                val wildcards = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val entry = arr.getString(i).lowercase().trim()
                    if (entry.startsWith("*.")) {
                        wildcards.add(entry.removePrefix("*."))
                    } else {
                        exact.add(entry)
                    }
                }
                val policy = DetectPolicy(exact, wildcards)
                instance = policy
                return policy
            }
        }
    }
}
