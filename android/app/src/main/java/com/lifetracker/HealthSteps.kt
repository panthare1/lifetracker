package com.lifetracker

import android.content.Context
import android.content.Intent
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant

/**
 * Steps come from Health Connect, which Samsung Health / Google Fit / a watch
 * write to all day. (Reading the step sensor ourselves doesn't work: Android
 * stops delivering sensor events to apps in the background.)
 */
object HealthSteps {
    private val READ_STEPS = HealthPermission.getReadPermission(StepsRecord::class)
    private const val READ_IN_BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

    enum class State { UNAVAILABLE, NEEDS_UPDATE, NO_PERMISSION, READY }

    private fun client(ctx: Context) = HealthConnectClient.getOrCreate(ctx)

    fun state(ctx: Context): State = when (HealthConnectClient.getSdkStatus(ctx)) {
        HealthConnectClient.SDK_AVAILABLE ->
            if (READ_STEPS in granted(ctx)) State.READY else State.NO_PERMISSION
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> State.NEEDS_UPDATE
        else -> State.UNAVAILABLE
    }

    private fun granted(ctx: Context): Set<String> =
        runCatching { runBlocking { client(ctx).permissionController.getGrantedPermissions() } }.getOrDefault(emptySet())

    private fun backgroundSupported(ctx: Context) = runCatching {
        client(ctx).features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    }.getOrDefault(false)

    /** True if steps can also be read by the background sync (not only while the app is open). */
    fun canReadInBackground(ctx: Context) = READ_IN_BACKGROUND in granted(ctx)

    /** Intent that shows Health Connect's permission screen. */
    fun permissionIntent(ctx: Context): Intent {
        val perms = mutableSetOf(READ_STEPS)
        if (backgroundSupported(ctx)) perms += READ_IN_BACKGROUND
        return PermissionController.createRequestPermissionResultContract().createIntent(ctx, perms)
    }

    /** Intent to install / update Health Connect from the Play Store. */
    fun installIntent(): Intent = Intent(Intent.ACTION_VIEW).setData(
        android.net.Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")
    )

    /**
     * Steps per (day, hour) from [start] to [end], de-duplicated across sources
     * (phone + watch). Null if Health Connect isn't set up or can't be read right now
     * (e.g. a background read without the background permission).
     */
    fun hourly(ctx: Context, start: Long, end: Long): Map<HourKey, Int>? {
        if (state(ctx) != State.READY) return null
        return runCatching {
            runBlocking {
                client(ctx).aggregateGroupByDuration(
                    AggregateGroupByDurationRequest(
                        metrics = setOf(StepsRecord.COUNT_TOTAL),
                        timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)),
                        timeRangeSlicer = Duration.ofHours(1),
                    )
                )
            }.mapNotNull { bucket ->
                val steps = bucket.result[StepsRecord.COUNT_TOTAL] ?: return@mapNotNull null
                val t = bucket.startTime.toEpochMilli()
                HourKey(TimeUtil.day(t), TimeUtil.hour(t)) to steps.toInt()
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
        }.getOrNull()
    }
}
