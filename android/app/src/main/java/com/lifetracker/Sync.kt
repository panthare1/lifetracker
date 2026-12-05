package com.lifetracker

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Accepts "https://x.supabase.co", with or without a trailing /rest/v1/ copied from the dashboard. */
fun cleanUrl(v: String) = v.trim().replace(Regex("(/rest/v1)?/*$"), "")

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    var url: String get() = cleanUrl(sp.getString("url", "")!!); set(v) = sp.edit().putString("url", cleanUrl(v)).apply()
    var apiKey: String get() = sp.getString("key", "")!!; set(v) = sp.edit().putString("key", v.trim()).apply()
    var syncKey: String get() = sp.getString("sync", "")!!; set(v) = sp.edit().putString("sync", v.trim()).apply()
    var device: String
        get() = sp.getString("device", null) ?: "phone-${Build.MODEL}"
        set(v) = sp.edit().putString("device", v.trim()).apply()
    var lastSync: Long get() = sp.getLong("lastSync", 0); set(v) = sp.edit().putLong("lastSync", v).apply()
    var lastStepSync: Long get() = sp.getLong("lastStepSync", 0); set(v) = sp.edit().putLong("lastStepSync", v).apply()
    var lastStatus: String get() = sp.getString("status", "Never synced")!!; set(v) = sp.edit().putString("status", v).apply()
    val configured get() = url.startsWith("https://") && apiKey.isNotEmpty() && syncKey.isNotEmpty()
}

object Sync {
    private const val JOB_ID = 42
    private const val MIN_INTERVAL = 25 * 60_000L
    private const val RETRY_BACKOFF = 5 * 60_000L

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        // Re-schedule jobs created by older versions (they had no backoff setting).
        if (js.getPendingJob(JOB_ID)?.initialBackoffMillis == RETRY_BACKOFF) return
        js.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(ctx, SyncJobService::class.java))
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                // A failed upload is retried after 5, 10, 20… min instead of waiting for the next period.
                .setBackoffCriteria(RETRY_BACKOFF, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
        )
    }

    /** Called by the background job every ~15 min. Returns false if the upload failed and should be retried. */
    fun periodic(ctx: Context): Boolean {
        val p = Prefs(ctx)
        if (System.currentTimeMillis() - p.lastSync < MIN_INTERVAL) return true
        return runCatching { !upload(ctx).startsWith("Error") }.getOrDefault(false)
    }

    /** Oldest history Android reliably keeps for usage events. */
    private const val MAX_DAYS_BACK = 8
    /** Health Connect lets an app read 30 days from before it was given access. */
    private const val MAX_STEP_DAYS_BACK = 29

    /** Days to (re)send: from the day before the last successful sync, at least 2, at most [max]. */
    private fun daysToSend(lastSync: Long, now: Long, max: Int = MAX_DAYS_BACK): Int {
        if (lastSync <= 0) return max
        val days = Math.round((TimeUtil.midnight(0, now) - TimeUtil.midnight(0, lastSync)) / 86_400_000.0).toInt() + 1
        return days.coerceIn(2, max)
    }

    /** Collects recent data and upserts it to Supabase. Returns a status line. */
    @Synchronized
    fun upload(ctx: Context): String {
        val p = Prefs(ctx)
        if (!p.configured) return "Not configured".also { p.lastStatus = it }
        if (!Permissions.hasUsageAccess(ctx)) return "Usage access not granted".also { p.lastStatus = it }
        return try {
            val now = System.currentTimeMillis()
            // Everything since the last successful sync (all Android keeps, ~1 week, the first time).
            // Re-sending days is harmless: rows are upserted.
            val daysBack = daysToSend(p.lastSync, now)
            val res = UsageCollector.collect(ctx, TimeUtil.midnight(daysBack + 1, now), now)
            val firstDay = TimeUtil.day(TimeUtil.midnight(daysBack, now))
            val dev = p.device

            val apps = JSONArray()
            res.apps.filter { it.key.day >= firstDay }.forEach { (k, v) ->
                apps.put(JSONObject().put("device", dev).put("day", k.day).put("hour", k.hour)
                    .put("app_id", k.app).put("app_name", UsageCollector.appName(ctx, k.app))
                    .put("ms", v.ms).put("launches", v.launches).put("notifications", v.notifications))
            }
            val sessions = JSONArray()
            res.sessions.filter { TimeUtil.day(it.start) >= firstDay }.forEach {
                sessions.put(JSONObject().put("device", dev)
                    .put("start_at", TimeUtil.iso(it.start)).put("end_at", TimeUtil.iso(it.end)))
            }
            val unlocks = JSONArray()
            res.unlocks.filter { it.key.day >= firstDay }.forEach { (k, v) ->
                unlocks.put(JSONObject().put("device", dev).put("day", k.day).put("hour", k.hour).put("count", v))
            }
            // Steps keep their own catch-up point: Health Connect keeps history, but may only be
            // readable while the app is open, so a background sync can't always fetch them.
            val stepDays = daysToSend(p.lastStepSync, now, MAX_STEP_DAYS_BACK)
            val stepHours = HealthSteps.hourly(ctx, TimeUtil.midnight(stepDays, now), now)
            val steps = JSONArray()
            stepHours?.forEach { (k, v) ->
                steps.put(JSONObject().put("device", dev).put("day", k.day).put("hour", k.hour).put("steps", v))
            }
            val sleep = JSONArray()
            SleepEstimator.estimate(res.sessions, daysBack, now).forEach {
                sleep.put(JSONObject().put("device", dev).put("night", it.night)
                    .put("start_at", TimeUtil.iso(it.start)).put("end_at", TimeUtil.iso(it.end))
                    .put("minutes", it.minutes).put("wakeups", it.wakeups))
            }

            upsert(p, "app_usage", "device,day,hour,app_id", apps)
            upsert(p, "screen_sessions", "device,start_at", sessions)
            upsert(p, "unlocks", "device,day,hour", unlocks)
            upsert(p, "steps", "device,day,hour", steps)
            upsert(p, "sleep", "device,night", sleep)

            p.lastSync = now
            if (stepHours != null) p.lastStepSync = now
            val stepNote = when {
                stepHours != null -> "${steps.length()} step hours"
                HealthSteps.state(ctx) == HealthSteps.State.READY -> "steps on next app open"
                else -> "steps not set up"
            }
            "OK · ${apps.length()} app rows, ${sessions.length()} sessions, ${sleep.length()} nights, $stepNote"
                .also { p.lastStatus = "${TimeUtil.iso(now).substring(0, 16).replace('T', ' ')}  $it" }
        } catch (e: Exception) {
            "Error: ${e.message}".also { p.lastStatus = it }
        }
    }

    private fun upsert(p: Prefs, table: String, onConflict: String, rows: JSONArray) {
        if (rows.length() == 0) return
        // Chunk to keep requests small.
        val chunk = 500
        var i = 0
        while (i < rows.length()) {
            val part = JSONArray()
            for (j in i until minOf(i + chunk, rows.length())) part.put(rows.get(j))
            post(p, "${p.url}/rest/v1/$table?on_conflict=$onConflict", part.toString())
            i += chunk
        }
    }

    private fun post(p: Prefs, url: String, body: String) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.doOutput = true
            c.setRequestProperty("apikey", p.apiKey)
            c.setRequestProperty("x-sync-key", p.syncKey)
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Prefer", "resolution=merge-duplicates,return=minimal")
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) {
                val err = c.errorStream?.bufferedReader()?.readText()?.take(300)
                throw RuntimeException("HTTP $code on ${url.substringAfter("/rest/v1/").substringBefore('?')}: $err")
            }
        } finally {
            c.disconnect()
        }
    }
}
