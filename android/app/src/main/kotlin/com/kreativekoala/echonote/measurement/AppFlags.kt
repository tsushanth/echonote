package com.kreativekoala.echonote.measurement

import org.json.JSONObject

/** A tiny string store (SharedPreferences on a phone, a map in tests). */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

/**
 * Remote switches read from a static `app-flags.json` (see docs/language-funnel.md). Every switch is OFF unless the file
 * says a real JSON `true` for it; anything unexpected (bad JSON, the string "true", a number, a missing key) means OFF.
 *
 * The cache lives in its own store: `flag_<key>` = "1" or "0" and `flag_at` = the time of the last attempt. [fetch] returns
 * the file body or null when it could not be fetched. A failed fetch keeps the old values and only waits out the TTL, so a
 * phone that is offline never hammers the host and never flips a switch by accident.
 */
class AppFlags(
    private val store: KeyValueStore,
    private val fetch: () -> String?,
    private val nowMs: () -> Long,
    private val keys: List<String>,
    private val ttlMs: Long = TTL_MS
) {
    /** The last stored value. Never touches the network, so it is safe to call from anywhere. */
    fun cached(key: String): Boolean = store.getString(prefKey(key)) == "1"

    /** Fetches the file when the stored copy is older than the TTL. Call from a background thread only. Never throws. */
    fun refreshIfStale() {
        try {
            val last = store.getString(AT_KEY)?.toLongOrNull() ?: 0L
            val now = nowMs()
            if (now - last in 0..ttlMs) return
            val body = try { fetch() } catch (_: Throwable) { null }
            if (body != null) for (key in keys) store.putString(prefKey(key), if (parse(body, key)) "1" else "0")
            store.putString(AT_KEY, now.toString())
        } catch (_: Throwable) { }
    }

    companion object {
        const val TTL_MS = 12 * 3600 * 1000L
        private const val AT_KEY = "flag_at"
        private fun prefKey(key: String) = "flag_$key"

        /** True only for a real JSON true under [key]. */
        fun parse(json: String?, key: String): Boolean = try {
            json != null && JSONObject(json).opt(key) == true
        } catch (_: Throwable) { false }
    }
}
