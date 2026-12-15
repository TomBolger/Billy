package com.tombo.billyassistant.companion.adaptiveinfo

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.tombo.billyassistant.companion.settings.CompanionSettings
import com.tombo.billyassistant.companion.settings.SettingsStore
import java.util.concurrent.TimeUnit

/** Runs Billy's Gather for the AdaptiveInfo watchface every half hour while the phone has a network. */
class FaceGatherWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val settings = SettingsStore(applicationContext).load()
        if (!wanted(settings)) return Result.success()
        val outcome = FaceGather(applicationContext, settings).run()
        FaceGatherStatus(applicationContext).save(outcome)
        return Result.success()
    }

    companion object {
        private const val NAME = "adaptiveinfo-gather"

        fun wanted(settings: CompanionSettings): Boolean =
            settings.gatherForFace && AdaptiveInfoLink { settings.adaptiveInfoUrl }.configured() && settings.geminiApiKey.isNotBlank()

        /** Starts or stops the half-hourly Gather to match the settings. */
        fun schedule(context: Context, settings: CompanionSettings) {
            val work = WorkManager.getInstance(context)
            if (!wanted(settings)) {
                work.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<FaceGatherWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

/** The last Gather, for the companion's screen. */
class FaceGatherStatus(context: Context) {
    private val prefs = context.getSharedPreferences("adaptiveinfo_gather", Context.MODE_PRIVATE)

    fun save(outcome: FaceGather.Outcome, at: Long = System.currentTimeMillis()) {
        prefs.edit().putLong("at", at).putBoolean("ok", outcome.ok).putString("summary", outcome.summary).apply()
    }

    fun at(): Long = prefs.getLong("at", 0L)
    fun ok(): Boolean = prefs.getBoolean("ok", false)
    fun summary(): String = prefs.getString("summary", "").orEmpty()
}
