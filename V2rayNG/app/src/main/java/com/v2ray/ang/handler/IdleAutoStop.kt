package com.v2ray.ang.handler

/**
 * Turns the tunnel off after a long, genuinely idle period so a forgotten connection does not
 * keep a radio wake-up path (and the VPN service) alive. "Idle" means the screen has been off and
 * no meaningful traffic moved for the whole timeout, so background music, downloads or calls keep
 * the VPN up. Configurable from Settings; see [PREF_ENABLED] and [PREF_MINUTES].
 */
object IdleAutoStop {

    const val PREF_ENABLED = "pref_satra_idle_stop_enabled"
    const val PREF_MINUTES = "pref_satra_idle_stop_minutes"

    /** The user's requested "more than an hour with the phone untouched". */
    const val DEFAULT_MINUTES = 60L

    /** Choices offered in Settings, minutes. */
    val OPTIONS = listOf(30L, 60L, 120L, 240L)

    /** Bytes in the sliding window that count as real activity (~2 MiB / 5 min ≈ 7 KB/s). */
    const val ACTIVE_BYTES = 2L * 1024L * 1024L
    const val WINDOW_MINUTES = 5

    fun isEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_ENABLED, true)

    fun timeoutMinutes(): Long =
        MmkvManager.decodeSettingsLong(PREF_MINUTES, DEFAULT_MINUTES).takeIf { it in OPTIONS } ?: DEFAULT_MINUTES

    /**
     * @param screenOffSinceMs when the screen turned off (0 while it is on)
     * @param lastActivityMs last moment with the screen on or meaningful traffic
     */
    fun shouldStop(
        enabled: Boolean,
        nowMs: Long,
        screenOffSinceMs: Long,
        lastActivityMs: Long,
        timeoutMinutes: Long,
    ): Boolean {
        if (!enabled) return false
        val timeoutMs = timeoutMinutes.coerceAtLeast(1L) * 60_000L
        if (screenOffSinceMs <= 0L) return false
        if (nowMs - screenOffSinceMs < timeoutMs) return false
        return nowMs - lastActivityMs >= timeoutMs
    }

    /**
     * Sliding per-minute byte window used to tell sustained traffic (a stream) from a short
     * sync burst. Pure and clock-injected so it can be unit tested.
     */
    class TrafficWindow(private val spanMinutes: Int = WINDOW_MINUTES) {
        private val buckets = LongArray(spanMinutes)
        private var lastMinute = -1L

        fun add(nowMs: Long, bytes: Long) {
            val minute = nowMs / 60_000L
            if (lastMinute < 0L) {
                lastMinute = minute
            } else if (minute > lastMinute) {
                val gap = (minute - lastMinute).coerceAtMost(spanMinutes.toLong()).toInt()
                for (i in 1..gap) {
                    buckets[((lastMinute + i) % spanMinutes).toInt()] = 0L
                }
                lastMinute = minute
            }
            if (bytes > 0L) buckets[(minute % spanMinutes).toInt()] += bytes
        }

        fun bytes(): Long {
            var sum = 0L
            for (b in buckets) sum += b
            return sum
        }

        fun isActive(): Boolean = bytes() >= ACTIVE_BYTES
    }
}
