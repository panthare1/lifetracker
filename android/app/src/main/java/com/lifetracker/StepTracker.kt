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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The hardware step counter reports a running total since the last reboot.
 * We sample it every ~15 minutes and turn the differences into steps per hour.
 */
object StepTracker {
    private const val KEEP_MS = 10L * 24 * 3600 * 1000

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
        synchronized(this) {
            val kept = readSamples(ctx).filter { now - it.first < KEEP_MS } + (now to value.toLong())
            file(ctx).writeText(kept.joinToString("\n") { "${it.first},${it.second}" })
        }
    }

    private fun readSamples(ctx: Context): List<Pair<Long, Long>> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split(",")
            if (p.size == 2) p[0].toLongOrNull()?.let { t -> p[1].toLongOrNull()?.let { t to it } } else null
        }.sortedBy { it.first }
    }

    /** Steps per (day, hour), spreading each sample gap's steps evenly over time. */
    fun hourly(ctx: Context): Map<HourKey, Int> {
        val samples = synchronized(this) { readSamples(ctx) }
        val acc = HashMap<HourKey, Double>()
        for (i in 1 until samples.size) {
            val (t1, c1) = samples[i - 1]
            val (t2, c2) = samples[i]
            if (t2 <= t1) continue
            val delta = if (c2 >= c1) c2 - c1 else c2 // counter reset => phone rebooted
            if (delta <= 0) continue
            val span = (t2 - t1).toDouble()
            TimeUtil.splitByHour(t1, t2) { d, h, ms ->
                val k = HourKey(d, h)
                acc[k] = (acc[k] ?: 0.0) + delta * ms / span
            }
        }
        return acc.mapValues { Math.round(it.value).toInt() }
    }
}
