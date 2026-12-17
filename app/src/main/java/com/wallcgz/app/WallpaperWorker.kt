package com.wallcgz.app

import android.app.WallpaperManager
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.withLock
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class WallpaperWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "WallpaperWorker"
        private const val MAX_RETRIES = 3
        // ~16 MP intermediate cap (~64 MiB in ARGB_8888) to prevent OOM on panoramas
        private const val MAX_INTERMEDIATE_PIXELS = 16_000_000L
    }

    private data class WorkerSnapshot(
        val folders: List<FolderEntry>,
        val configVersion: Long,
        val lastIndex: Int,
        val isShuffle: Boolean
    )

    override suspend fun doWork(): Result {
        val wallpaperManager = WallpaperManager.getInstance(context)
        if (!wallpaperManager.isWallpaperSupported || !wallpaperManager.isSetWallpaperAllowed) {
            WallpaperPrefs.stateMutex.withLock {
                WallpaperPrefs.setStatus(context, WallpaperStatus.WALLPAPER_DISALLOWED)
            }
            return Result.failure()
        }

        // Snapshot configuration under lock
        val snapshot = WallpaperPrefs.stateMutex.withLock {
            val state = WallpaperPrefs.readState(context)
            WorkerSnapshot(
                folders = state.folders,
                configVersion = state.configVersion,
                lastIndex = WallpaperPrefs.getLastIndex(context),
                isShuffle = state.isShuffle
            )
        }

        if (snapshot.folders.isEmpty()) return Result.failure()

        val updatedFolders = ArrayList<FolderEntry>(snapshot.folders.size)
        val imagePools = ArrayList<List<ScannedImage>>()

        for (folder in snapshot.folders) {
            when (val scanResult = FolderScanner.scan(context, folder.uri)) {
                is FolderScanResult.PermissionLost -> {
                    updatedFolders.add(folder.copy(imageCount = 0, hasPermission = false))
                }
                is FolderScanResult.Success -> {
                    updatedFolders.add(
                        folder.copy(
                            name = scanResult.folderName,
                            imageCount = scanResult.images.size,
                            hasPermission = true
                        )
                    )
                    imagePools.add(scanResult.images)
                }
            }
        }

        WallpaperPrefs.updateFoldersSnapshot(
            context = context,
            expectedVersion = snapshot.configVersion,
            updatedFolders = updatedFolders
        )

        val images = WallpaperPlanner.flattenDistinctPools(imagePools) { it.uri.toString() }
        val scanOutcome = WallpaperPlanner.evaluateMultiFolderScan(
            updatedFolders.map { MultiFolderScanInput(it.hasPermission, it.imageCount) }
        )

        when (scanOutcome) {
            MultiFolderOutcome.ALL_PERMISSIONS_LOST -> {
                commitStatusIfCurrent(snapshot.configVersion, WallpaperStatus.PERMISSION_LOST)
                return Result.failure()
            }
            MultiFolderOutcome.NO_USABLE_IMAGES -> {
                commitStatusIfCurrent(snapshot.configVersion, WallpaperStatus.NO_USABLE_IMAGES)
                return Result.failure()
            }
            MultiFolderOutcome.OK -> {
                if (images.isEmpty()) {
                    commitStatusIfCurrent(snapshot.configVersion, WallpaperStatus.NO_USABLE_IMAGES)
                    return Result.failure()
                }
            }
        }

        val (targetW, targetH) = getTargetDimensions(wallpaperManager)
        val candidateOrder = WallpaperPlanner.computeCandidateOrder(
            imageCount = images.size,
            lastIndex = snapshot.lastIndex,
            isShuffle = snapshot.isShuffle
        )

        var lastDecodeFailure: String? = null
        var sawSecurityError = false
        var sawDecodeOrMissingError = false

        for (candidateIndex in candidateOrder) {
            // Abort early if the user modified the folder list while we were iterating
            if (WallpaperPrefs.getConfigVersion(context) != snapshot.configVersion) {
                chainShortIntervalIfNeeded()
                return Result.success()
            }

            val candidate = images[candidateIndex]
            val candidateUri = candidate.uri
            var bitmap: Bitmap? = null

            try {
                val decoded = decodeBoundedCenterCrop(candidateUri, targetW, targetH)
                if (decoded == null) {
                    sawDecodeOrMissingError = true
                    lastDecodeFailure = "${candidate.name}: decoder returned null (target=${targetW}x${targetH})"
                    continue
                }
                bitmap = decoded

                // Serialize wallpaper application + index commit with folder changes
                val applyResult = WallpaperPrefs.stateMutex.withLock {
                    if (WallpaperPrefs.getConfigVersion(context) != snapshot.configVersion) {
                        // Folder list changed while decoding; discard stale bitmap
                        return@withLock Result.success()
                    }

                    val activeTarget = WallpaperPrefs.readState(context).target
                    val wallpaperId = wallpaperManager.setBitmap(
                        bitmap,
                        null,
                        false, // allowBackup = false (avoids Google Backup re-uploads)
                        activeTarget.flags
                    )

                    if (wallpaperId > 0) {
                        WallpaperPrefs.setLastIndex(context, candidateIndex)
                        WallpaperPrefs.setStatus(context, WallpaperStatus.OK)
                        Result.success()
                    } else {
                        retryOrFail()
                    }
                }
                if (applyResult == Result.success()) {
                    chainShortIntervalIfNeeded()
                }
                return applyResult
            } catch (e: FileNotFoundException) {
                Log.w(TAG, "Skipping missing file: $candidateUri", e)
                sawDecodeOrMissingError = true
                lastDecodeFailure = "${candidate.name}: FileNotFoundException: ${e.message}"
                continue
            } catch (e: ImageDecoder.DecodeException) {
                Log.w(TAG, "Skipping undecodable image: $candidateUri", e)
                sawDecodeOrMissingError = true
                lastDecodeFailure = "${candidate.name}: DecodeException(err=${e.error}): ${e.message}"
                continue
            } catch (e: SecurityException) {
                Log.w(TAG, "Permission lost decoding $candidateUri", e)
                sawSecurityError = true
                lastDecodeFailure = "${candidate.name}: SecurityException: ${e.message}"
                continue
            } catch (e: IOException) {
                Log.w(TAG, "Transient I/O error decoding $candidateUri", e)
                return retryOrFail()
            } finally {
                bitmap?.recycle()
            }
        }

        // Every candidate failed to decode or lost read access
        val terminalStatus = if (sawSecurityError && !sawDecodeOrMissingError) {
            WallpaperStatus.PERMISSION_LOST
        } else {
            WallpaperStatus.NO_USABLE_IMAGES
        }
        commitStatusIfCurrent(
            snapshot.configVersion,
            terminalStatus,
            lastDecodeFailure
        )
        return Result.failure()
    }

    private fun chainShortIntervalIfNeeded() {
        if (!isStopped &&
            inputData.getBoolean(WallpaperScheduler.KEY_CHAIN_SHORT_INTERVAL, false)
        ) {
            WallpaperScheduler.scheduleNextShortIntervalIfActive(context)
        }
    }

    private suspend fun commitStatusIfCurrent(
        expectedVersion: Long,
        status: WallpaperStatus,
        detail: String? = null
    ) {
        WallpaperPrefs.stateMutex.withLock {
            if (WallpaperPrefs.getConfigVersion(context) == expectedVersion) {
                WallpaperPrefs.setStatus(context, status, detail)
            }
        }
    }

    private fun retryOrFail(): Result =
        if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()

    private fun decodeBoundedCenterCrop(uri: Uri, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        WallpaperPlanner.useNonNullStream(
            stream = context.contentResolver.openInputStream(uri),
            uriLabel = uri.toString()
        ) { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }

        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW > 0 && srcH > 0) {
            val coverScale = max(targetW.toFloat() / srcW, targetH.toFloat() / srcH)
            val intermediatePixels = (srcW * coverScale).toLong() * (srcH * coverScale).toLong()

            if (intermediatePixels > MAX_INTERMEDIATE_PIXELS) {
                // Try sampled region decoding first to avoid allocating the full panorama
                decodeViaRegionDecoder(uri, srcW, srcH, targetW, targetH)?.let { return it }
            }
        }

        // Default path (and fallback for formats BitmapRegionDecoder doesn't support):
        // cap intermediate pixel count before applying center-crop.
        return try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val spec = WallpaperPlanner.computeCappedDecodeSpec(
                    srcWidth = info.size.width,
                    srcHeight = info.size.height,
                    targetWidth = targetW,
                    targetHeight = targetH,
                    maxIntermediatePixels = MAX_INTERMEDIATE_PIXELS
                )

                decoder.setTargetSize(spec.scaledWidth, spec.scaledHeight)
                decoder.setCrop(
                    Rect(
                        spec.cropLeft,
                        spec.cropTop,
                        spec.cropLeft + spec.cropWidth,
                        spec.cropTop + spec.cropHeight
                    )
                )
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: ImageDecoder.DecodeException) {
            Log.w(TAG, "ImageDecoder failed for $uri; trying BitmapFactory fallback", e)
            decodeViaSampledBitmapFactory(uri, srcW, srcH, targetW, targetH)
                ?: throw e
        }
    }

    private fun decodeViaSampledBitmapFactory(
        uri: Uri,
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        while ((srcW / (sampleSize * 2)) >= targetW &&
            (srcH / (sampleSize * 2)) >= targetH
        ) {
            sampleSize *= 2
        }
        while (((srcW / sampleSize).toLong() * (srcH / sampleSize).toLong()) > MAX_INTERMEDIATE_PIXELS) {
            sampleSize *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        } ?: return null

        val targetAspect = targetW.toFloat() / targetH.toFloat()
        val decodedAspect = decoded.width.toFloat() / decoded.height.toFloat()
        val (cropW, cropH) = if (decodedAspect > targetAspect) {
            min(decoded.width, (decoded.height * targetAspect).roundToInt().coerceAtLeast(1)) to decoded.height
        } else {
            decoded.width to min(decoded.height, (decoded.width / targetAspect).roundToInt().coerceAtLeast(1))
        }
        val cropLeft = (decoded.width - cropW) / 2
        val cropTop = (decoded.height - cropH) / 2

        if (cropLeft == 0 && cropTop == 0 && cropW == decoded.width && cropH == decoded.height) {
            return decoded
        }

        return try {
            Bitmap.createBitmap(decoded, cropLeft, cropTop, cropW, cropH)
        } finally {
            decoded.recycle()
        }
    }

    private fun decodeViaRegionDecoder(
        uri: Uri,
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        val spec = WallpaperPlanner.computeRegionCropSpec(srcW, srcH, targetW, targetH)
        val cropRect = Rect(spec.left, spec.top, spec.right, spec.bottom)

        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val regionDecoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(stream)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(stream, false)
                } ?: return null

                try {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = spec.sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    regionDecoder.decodeRegion(cropRect, opts)
                } finally {
                    regionDecoder.recycle()
                }
            }
        } catch (_: IOException) {
            // Format not supported by BitmapRegionDecoder; fall back to capped ImageDecoder
            null
        }
    }

    private fun getTargetDimensions(wallpaperManager: WallpaperManager): Pair<Int, Int> {
        val metrics = Resources.getSystem().displayMetrics
        val displayW = metrics.widthPixels
        val displayH = metrics.heightPixels

        val desiredW = wallpaperManager.desiredMinimumWidth
        val desiredH = wallpaperManager.desiredMinimumHeight

        val width = if (desiredW > 0) desiredW else displayW
        val height = if (desiredH > 0) desiredH else displayH
        return Pair(width, height)
    }
}
