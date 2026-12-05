package com.lifetracker

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class HourKey(val day: String, val hour: Int)
data class AppHourKey(val day: String, val hour: Int, val app: String)
class AppHour { var ms = 0L; var launches = 0; var notifications = 0 }
data class Session(val start: Long, val end: Long, val ongoing: Boolean = false) {
    val duration get() = end - start
}

class UsageResult(
    val apps: Map<AppHourKey, AppHour>,
    val sessions: List<Session>,
    val unlocks: Map<HourKey, Int>,
)

object TimeUtil {
    private val dayFmt = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    private val isoFmt = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US) }

    fun day(t: Long): String = dayFmt.get()!!.format(t)
    fun iso(t: Long): String = isoFmt.get()!!.format(t)
    fun hour(t: Long): Int = Calendar.getInstance().apply { timeInMillis = t }.get(Calendar.HOUR_OF_DAY)

    /** Local midnight `daysAgo` days before today. */
    fun midnight(daysAgo: Int, now: Long = System.currentTimeMillis()): Long =
        Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -daysAgo)
        }.timeInMillis

    /** Calls [f] once per clock hour that [start, end) touches, with the ms inside it. */
    inline fun splitByHour(start: Long, end: Long, f: (day: String, hour: Int, ms: Long) -> Unit) {
        var s = start
        val cal = Calendar.getInstance()
        while (s < end) {
            cal.timeInMillis = s
            val h = cal.get(Calendar.HOUR_OF_DAY)
            cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
            cal.add(Calendar.HOUR_OF_DAY, 1)
            val e = minOf(end, cal.timeInMillis)
            f(day(s), h, e - s)
            s = e
        }
    }
}

object UsageCollector {
    // Hidden constant in the SDK; reported for notifications posted by an app.
    private const val NOTIFICATION_INTERRUPTION = 12

    fun collect(ctx: Context, from: Long, to: Long): UsageResult {
        val usm = ctx.getSystemService(UsageStatsManager::class.java)
        val ignored = ignoredPackages(ctx)
        val apps = HashMap<AppHourKey, AppHour>()
        val sessions = ArrayList<Session>()
        val unlocks = HashMap<HourKey, Int>()

        var fgPkg: String? = null
        var fgStart = 0L
        var lastClosedPkg: String? = null
        var lastClosedAt = 0L
        var screenOnAt: Long? = null

        fun bucket(day: String, hour: Int, pkg: String) =
            apps.getOrPut(AppHourKey(day, hour, pkg)) { AppHour() }

        fun closeForeground(t: Long) {
            val pkg = fgPkg ?: return
            if (pkg !in ignored && t > fgStart) {
                TimeUtil.splitByHour(fgStart, t) { d, h, ms -> bucket(d, h, pkg).ms += ms }
            }
            lastClosedPkg = pkg; lastClosedAt = t
            fgPkg = null
        }

        val events = usm.queryEvents(from, to)
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val t = e.timeStamp
            val pkg = e.packageName
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (fgPkg != pkg) {
                        closeForeground(t)
                        val quickReturn = pkg == lastClosedPkg && t - lastClosedAt < 3000
                        if (!quickReturn && pkg !in ignored) {
                            bucket(TimeUtil.day(t), TimeUtil.hour(t), pkg).launches++
                        }
                        fgPkg = pkg; fgStart = t
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED ->
                    if (pkg == fgPkg) closeForeground(t)
                UsageEvents.Event.SCREEN_INTERACTIVE -> if (screenOnAt == null) screenOnAt = t
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    closeForeground(t)
                    screenOnAt?.let { if (t > it) sessions.add(Session(it, t)) }
                    screenOnAt = null
                }
                UsageEvents.Event.KEYGUARD_HIDDEN -> {
                    val k = HourKey(TimeUtil.day(t), TimeUtil.hour(t))
                    unlocks[k] = (unlocks[k] ?: 0) + 1
                }
                NOTIFICATION_INTERRUPTION ->
                    if (pkg !in ignored) bucket(TimeUtil.day(t), TimeUtil.hour(t), pkg).notifications++
            }
        }
        closeForeground(to)
        screenOnAt?.let { if (to > it) sessions.add(Session(it, to, ongoing = true)) }
        return UsageResult(apps, sessions, unlocks)
    }

    /** Home screen launchers and system UI are not "apps you use". */
    private fun ignoredPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launchers = pm.queryIntentActivities(home, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
        return (launchers + listOf("com.android.systemui", "android", ctx.packageName)).toSet()
    }

    private val labelCache = HashMap<String, String>()
    fun appName(ctx: Context, pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }
}
