package com.wallcgz.app

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

object WallpaperScheduler {
    private const val PERIODIC_WORK_NAME = "periodic_wallpaper_changer"
    private const val SHORT_INTERVAL_WORK_NAME = "short_interval_wallpaper_changer"
    private const val MANUAL_WORK_NAME = "manual_wallpaper_change"
    private const val PERIODIC_FOLDER_SCAN_NAME = "periodic_folder_scan"
    private const val MANUAL_FOLDER_SCAN_NAME = "manual_folder_scan"

    const val KEY_CHAIN_SHORT_INTERVAL = "chain_short_interval"
    const val KEY_AUTOMATIC_FOLDER_SCAN = "automatic_folder_scan"

    fun schedule(
        context: Context,
        intervalMinutes: Long,
        changeImmediately: Boolean = false
    ) {
        val safeMinutes = intervalMinutes.coerceAtLeast(1L)
        val workManager = WorkManager.getInstance(context)

        if (WallpaperPlanner.isShortInterval(safeMinutes)) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            enqueueShortIntervalWork(workManager, safeMinutes, changeImmediately)
        } else {
            workManager.cancelUniqueWork(SHORT_INTERVAL_WORK_NAME)
            val requestBuilder = PeriodicWorkRequestBuilder<WallpaperWorker>(
                repeatInterval = safeMinutes,
                repeatIntervalTimeUnit = TimeUnit.MINUTES
            )
            if (!changeImmediately) {
                requestBuilder.setInitialDelay(safeMinutes, TimeUnit.MINUTES)
            }
            workManager.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                requestBuilder.build()
            )
        }

        WallpaperPrefs.setIntervalMinutes(context, safeMinutes)
        WallpaperPrefs.setPaused(context, false)
    }

    fun scheduleNextShortIntervalIfActive(context: Context) {
        val state = WallpaperPrefs.readState(context)
        if (state.isPaused || state.folders.isEmpty()) return
        if (!WallpaperPlanner.isShortInterval(state.intervalMinutes)) return

        enqueueShortIntervalWork(
            workManager = WorkManager.getInstance(context),
            intervalMinutes = state.intervalMinutes,
            changeImmediately = false
        )
    }

    private fun enqueueShortIntervalWork(
        workManager: WorkManager,
        intervalMinutes: Long,
        changeImmediately: Boolean
    ) {
        val requestBuilder = OneTimeWorkRequestBuilder<WallpaperWorker>()
            .setInputData(workDataOf(KEY_CHAIN_SHORT_INTERVAL to true))

        if (!changeImmediately) {
            requestBuilder.setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
        }

        workManager.enqueueUniqueWork(
            SHORT_INTERVAL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            requestBuilder.build()
        )
    }

    fun changeNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<WallpaperWorker>().build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            MANUAL_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun scanFoldersNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            MANUAL_FOLDER_SCAN_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<FolderScanWorker>().build()
        )
    }

    fun syncFolderScanSchedule(context: Context) {
        val state = WallpaperPrefs.readState(context)
        val workManager = WorkManager.getInstance(context)
        val minutes = state.autoScanIntervalMinutes?.toLong()
        if (minutes == null || state.folders.isEmpty()) {
            workManager.cancelUniqueWork(PERIODIC_FOLDER_SCAN_NAME)
            return
        }

        val request = PeriodicWorkRequestBuilder<FolderScanWorker>(minutes, TimeUnit.MINUTES)
            .setInitialDelay(minutes, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_AUTOMATIC_FOLDER_SCAN to true))
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_FOLDER_SCAN_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun pause(context: Context) {
        cancelScheduledRotations(context)
        WallpaperPrefs.setPaused(context, true)
    }

    fun cancelScheduledRotations(context: Context) {
        val workManager = WorkManager.getInstance(context)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(SHORT_INTERVAL_WORK_NAME)
    }

    fun resume(context: Context) {
        val savedMinutes = WallpaperPrefs.readState(context).intervalMinutes
        schedule(context, savedMinutes, changeImmediately = false)
    }

    fun observeManualChangeInProgress(context: Context): Flow<Boolean> =
        observeWorkInProgress(context, MANUAL_WORK_NAME)

    fun observeManualFolderScanInProgress(context: Context): Flow<Boolean> =
        observeWorkInProgress(context, MANUAL_FOLDER_SCAN_NAME)

    private fun observeWorkInProgress(context: Context, workName: String): Flow<Boolean> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(workName)
            .map { workInfos ->
                workInfos.any {
                    it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
                }
            }
}
