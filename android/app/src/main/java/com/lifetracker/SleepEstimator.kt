package com.lifetracker

data class SleepNight(
    val night: String, val start: Long, val end: Long, val wakeups: Int,
) {
    val minutes get() = ((end - start) / 60000).toInt()
}

/**
 * Sleep ≈ the longest stretch with the screen off between 19:00 and 15:00 the
 * next day. Screen-on moments shorter than 3 minutes (checking the time, a
 * notification) don't break the stretch; they're counted as wake-ups.
 */
object SleepEstimator {
    private const val HOUR = 3600_000L
    private const val BRIEF_MS = 3 * 60_000L
    private const val MIN_SLEEP_MS = 3 * HOUR

    fun estimate(sessions: List<Session>, nightsBack: Int, now: Long = System.currentTimeMillis()): List<SleepNight> {
        val sorted = sessions.sortedBy { it.start }
        val result = ArrayList<SleepNight>()
        for (daysAgo in nightsBack downTo 1) {
            val winStart = TimeUtil.midnight(daysAgo, now) + 19 * HOUR
            val winEnd = TimeUtil.midnight(daysAgo - 1, now) + 15 * HOUR
            val inWindow = sorted.filter { it.end > winStart && it.start < winEnd }
            val significant = inWindow.filter { it.duration >= BRIEF_MS }

            var bestStart = -1L; var bestEnd = -1L
            var cursor = winStart
            for (s in significant + Session(winEnd, winEnd)) {
                val gapStart = maxOf(cursor, winStart)
                val gapEnd = minOf(s.start, winEnd)
                if (gapEnd - gapStart > bestEnd - bestStart) { bestStart = gapStart; bestEnd = gapEnd }
                cursor = maxOf(cursor, s.end)
            }
            if (bestEnd - bestStart < MIN_SLEEP_MS) continue
            // Not finished yet (still asleep, or the window hasn't closed).
            if (bestEnd >= now || (bestEnd == winEnd && winEnd > now)) continue

            val wakeups = inWindow.count { it.duration < BRIEF_MS && it.start >= bestStart && it.end <= bestEnd }
            result.add(SleepNight(TimeUtil.day(winStart), bestStart, bestEnd, wakeups))
        }
        return result
    }
}
