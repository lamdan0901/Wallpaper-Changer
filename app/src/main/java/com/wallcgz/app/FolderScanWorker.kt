package com.wallcgz.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class FolderScanWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val isAutomatic = inputData.getBoolean(WallpaperScheduler.KEY_AUTOMATIC_FOLDER_SCAN, false)
        if (!isAutomatic || WallpaperPrefs.readState(applicationContext).autoScanIntervalMinutes != null) {
            FolderScanner.scanConfiguredFolders(applicationContext)
        }
        return Result.success()
    }
}
