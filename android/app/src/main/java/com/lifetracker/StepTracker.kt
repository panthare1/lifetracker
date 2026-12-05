package com.lifetracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The hardware step counter reports a running total since the last reboot.
 * We sample it every ~15 minutes and turn the differences into steps per hour.
 */
object StepTracker {
    private const val KEEP_MS = 10L * 24 * 3600 * 1000
    /** Boot time is derived from two clocks, so allow for clock adjustments. */
    private const val REBOOT_SLACK_MS = 60_000L

    private fun file(ctx: Context) = File(ctx.filesDir, "step_samples.csv")

    fun hasPermission(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    fun hasSensor(ctx: Context) =
        ctx.getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null

    /** Reads the current counter value (blocks up to 10 s) and stores it. */
    fun recordSample(ctx: Context) {
        if (!hasPermission(ctx)) return
        val sm = ctx.getSystemService(SensorManager::class.java)
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        val latch = CountDownLatch(1)
        var value = -1f
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                value = event.values[0]; latch.countDown()
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        val thread = HandlerThread("steps").apply { start() }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper))
        latch.await(10, TimeUnit.SECONDS)
        sm.unregisterListener(listener)
        thread.quitSafely()
        if (value < 0) return

        val now = System.currentTimeMillis()
        val boot = now - SystemClock.elapsedRealtime()
        synchronized(this) {
            val kept = readSamples(ctx).filter { now - it.time < KEEP_MS } + Sample(now, value.toLong(), boot)
            // Write to a temp file then rename, so a shutdown mid-write can't corrupt the history.
            val tmp = File(ctx.filesDir, "step_samples.tmp")
            tmp.writeText(kept.joinToString("\n") { "${it.time},${it.count},${it.boot ?: ""}" })
            tmp.renameTo(file(ctx))
        }
    }

    /** [boot] = when the phone last booted (null for samples saved by older versions). */
    private data class Sample(val time: Long, val count: Long, val boot: Long?)

    private fun readSamples(ctx: Context): List<Sample> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split(",")
            val t = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val c = p.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            Sample(t, c, p.getOrNull(2)?.toLongOrNull())
        }.sortedBy { it.time }
    }

    /** Steps per (day, hour), spreading each sample gap's steps evenly over time. */
    fun hourly(ctx: Context): Map<HourKey, Int> {
        val samples = synchronized(this) { readSamples(ctx) }
        val acc = HashMap<HourKey, Double>()
        for (i in 1 until samples.size) {
            val (t1, c1) = samples[i - 1]
            val (t2, c2, boot2) = samples[i]
            if (t2 <= t1) continue
            // The counter restarts from 0 on reboot. Detect that from the boot time
            // (works even if more steps were taken since boot than before it).
            val rebooted = c2 < c1 || (boot2 != null && boot2 > t1 + REBOOT_SLACK_MS)
            val delta = if (rebooted) c2 else c2 - c1
            if (delta <= 0) continue
            // After a reboot, the steps were all taken after the phone came back on.
            val from = if (rebooted && boot2 != null) boot2.coerceIn(t1, t2 - 1) else t1
            val span = (t2 - from).toDouble()
            TimeUtil.splitByHour(from, t2) { d, h, ms ->
                val k = HourKey(d, h)
                acc[k] = (acc[k] ?: 0.0) + delta * ms / span
            }
        }
        return acc.mapValues { Math.round(it.value).toInt() }
    }
}
