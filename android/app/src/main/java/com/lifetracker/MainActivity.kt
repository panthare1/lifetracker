package com.lifetracker

import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object Permissions {
    fun hasUsageAccess(ctx: Context): Boolean {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
        ) == AppOpsManager.MODE_ALLOWED
    }

    fun ignoresBatteryOptimization(ctx: Context) =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
}

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var permBox: LinearLayout
    private lateinit var summary: TextView
    private lateinit var status: TextView
    private val prefs by lazy { Prefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Sync.schedule(this)

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(32)) }
        val scroll = ScrollView(this).apply { addView(root) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)

        root.addView(text("LifeTracker", 26f, bold = true))
        root.addView(text("Screen time, apps, unlocks, steps and sleep — synced to your computer.", 14f).apply { alpha = 0.7f })

        root.addView(header("Permissions"))
        permBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(permBox)

        root.addView(header("Today"))
        summary = text("…", 15f)
        root.addView(summary)

        root.addView(header("Cloud sync"))
        val url = field("Supabase project URL (https://xxxx.supabase.co)", prefs.url)
        val key = field("Supabase publishable / anon key", prefs.apiKey)
        val sync = field("Sync key (the secret from schema.sql)", prefs.syncKey, secret = true)
        val dev = field("Device name", prefs.device)
        listOf(url, key, sync, dev).forEach { root.addView(it) }
        root.addView(button("Save settings") {
            prefs.url = url.text.toString(); prefs.apiKey = key.text.toString()
            prefs.syncKey = sync.text.toString(); prefs.device = dev.text.toString()
            status.text = "Saved."
        })
        root.addView(button("Sync now") {
            prefs.url = url.text.toString(); prefs.apiKey = key.text.toString()
            prefs.syncKey = sync.text.toString(); prefs.device = dev.text.toString()
            status.text = "Syncing…"
            Thread {
                val r = Sync.upload(this)
                runOnUiThread { status.text = r }
            }.start()
        })
        status = text(prefs.lastStatus, 13f).apply { alpha = 0.7f; setPadding(0, dp(8), 0, 0) }
        root.addView(status)
    }

    override fun onResume() {
        super.onResume()
        renderPermissions()
        refreshSummary()
        syncStepsIfDue()
    }

    private fun renderPermissions() {
        permBox.removeAllViews()
        val usage = Permissions.hasUsageAccess(this)
        permBox.addView(permRow("Usage access (screen time & apps)", usage) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        })
        // Health Connect calls are blocking IPC: check off the UI thread, then draw the row.
        val stepsRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        permBox.addView(stepsRow)
        Thread {
            val st = HealthSteps.state(this)
            val bg = st == HealthSteps.State.READY && HealthSteps.canReadInBackground(this)
            runOnUiThread {
                when (st) {
                    HealthSteps.State.READY -> {
                        stepsRow.addView(permRow("Steps (Health Connect)", true) {})
                        if (!bg) stepsRow.addView(text("Steps sync when you open this app (background reading isn't allowed on this phone).", 13f).apply { alpha = 0.7f })
                    }
                    HealthSteps.State.NO_PERMISSION -> stepsRow.addView(permRow("Steps (Health Connect)", false) {
                        runCatching { startActivityForResult(HealthSteps.permissionIntent(this), REQ_HEALTH) }
                    })
                    HealthSteps.State.NEEDS_UPDATE -> stepsRow.addView(permRow("Steps: update Health Connect", false) {
                        runCatching { startActivity(HealthSteps.installIntent()) }
                    })
                    HealthSteps.State.UNAVAILABLE -> stepsRow.addView(text("Steps: Health Connect isn't available on this phone.", 14f))
                }
            }
        }.start()
        permBox.addView(permRow("Run in background (no battery limits)", Permissions.ignoresBatteryOptimization(this)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
    }

    @Deprecated("Plain Activity API; fine for this app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_HEALTH) prefs.lastStepSync = 0 // fetch the full step history next sync
        // onResume follows and refreshes everything.
    }

    /** Steps may only be readable while the app is open, so sync them whenever it is. */
    private fun syncStepsIfDue() {
        if (!prefs.configured || System.currentTimeMillis() - prefs.lastStepSync < 20 * 60_000L) return
        Thread {
            if (HealthSteps.state(this) != HealthSteps.State.READY) return@Thread
            val r = Sync.upload(this)
            runOnUiThread { status.text = r }
        }.start()
    }

    private companion object { const val REQ_HEALTH = 7 }

    private fun refreshSummary() {
        if (!Permissions.hasUsageAccess(this)) { summary.text = "Grant usage access to see today's stats."; return }
        Thread {
            val now = System.currentTimeMillis()
            val today = TimeUtil.day(now)
            val res = UsageCollector.collect(this, TimeUtil.midnight(1, now), now)
            val todayApps = res.apps.filter { it.key.day == today }
            val perApp = todayApps.entries.groupBy { it.key.app }
                .mapValues { e -> e.value.sumOf { it.value.ms } to e.value.sumOf { it.value.launches } }
            val screenMs = res.sessions.sumOf { s ->
                val start = maxOf(s.start, TimeUtil.midnight(0, now)); maxOf(0L, s.end - start)
            }
            val unlocks = res.unlocks.filter { it.key.day == today }.values.sum()
            val notifs = todayApps.values.sumOf { it.notifications }
            val steps = HealthSteps.hourly(this, TimeUtil.midnight(0, now), now)?.values?.sum()
            val sleep = SleepEstimator.estimate(res.sessions, 1, now).lastOrNull()
            val top = perApp.entries.sortedByDescending { it.value.first }.take(6)

            val sb = StringBuilder()
            sb.append("Screen on: ${fmt(screenMs)}\n")
            sb.append("Unlocks: $unlocks   ·   Notifications: $notifs\n")
            sb.append("Steps: ${steps ?: "—"}\n")
            sb.append("Last night's sleep: ${sleep?.let { "${fmt(it.end - it.start)} (${TimeUtil.iso(it.start).substring(11, 16)}–${TimeUtil.iso(it.end).substring(11, 16)}, ${it.wakeups} wake-ups)" } ?: "not enough data yet"}\n\n")
            sb.append("Top apps:\n")
            top.forEach { (pkg, v) -> sb.append("  ${UsageCollector.appName(this, pkg)} — ${fmt(v.first)} · opened ${v.second}×\n") }
            runOnUiThread { summary.text = sb.toString().trimEnd() }
        }.start()
    }

    // --- tiny UI helpers ---
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun fmt(ms: Long): String { val m = ms / 60000; return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m" }
    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun header(s: String) = text(s, 18f, bold = true).apply { setPadding(0, dp(24), 0, dp(8)) }
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setOnClickListener { onClick() }
    }
    private fun field(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint; setText(value); isSingleLine = true
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
    private fun permRow(label: String, granted: Boolean, onFix: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(text((if (granted) "✓  " else "✗  ") + label, 15f).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!granted) addView(button("Allow") { onFix() })
        }
}
