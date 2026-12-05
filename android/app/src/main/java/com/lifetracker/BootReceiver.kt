package com.lifetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Takes a step-counter sample right before the phone shuts down (the counter
 * restarts from 0 on boot, so steps since the last periodic sample would
 * otherwise be lost) and right after it boots (marks where counting restarted).
 * The shutdown broadcast is best-effort: some phones don't deliver it, or
 * power off before the sample is saved.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SHUTDOWN, Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWEROFF" /* some vendors */ -> {}
            else -> return
        }
        val pending = goAsync()
        val app = ctx.applicationContext
        Thread {
            try {
                StepTracker.recordSample(app)
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) Sync.schedule(app)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
