package com.wallcgz.app

import java.io.Closeable
import java.io.FileNotFoundException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

data class RegionCropSpec(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val sampleSize: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class CappedDecodeSpec(
    val scaledWidth: Int,
    val scaledHeight: Int,
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int
)

enum class MultiFolderOutcome {
    OK,
    ALL_PERMISSIONS_LOST,
    NO_USABLE_IMAGES
}

data class MultiFolderScanInput(
    val hasPermission: Boolean,
    val imageCount: Int
)

object WallpaperPlanner {

    const val MIN_PERIODIC_INTERVAL_MINUTES = 15L
    private const val MINUTES_PER_HOUR = 60L
    private const val MINUTES_PER_DAY = 1440L

    private const val DIRECTORY_MIME_TYPE = "vnd.android.document/directory"
    private val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "bmp", "gif"
    )

    /**
     * Returns true when [intervalMinutes] is shorter than WorkManager's 15-minute
     * periodic floor and therefore must be scheduled via chained one-time work.
     */
    fun isShortInterval(intervalMinutes: Long): Boolean {
        require(intervalMinutes > 0L) {
            "intervalMinutes must be positive, got $intervalMinutes"
        }
        return intervalMinutes < MIN_PERIODIC_INTERVAL_MINUTES
    }

    /**
     * Formats an interval in minutes for preset chips and status summaries.
     */
    fun formatIntervalLabel(intervalMinutes: Long): String {
        require(intervalMinutes > 0L) {
            "intervalMinutes must be positive, got $intervalMinutes"
        }
        return when {
            intervalMinutes == MINUTES_PER_DAY -> "~1 day"
            intervalMinutes >= MINUTES_PER_HOUR && intervalMinutes % MINUTES_PER_HOUR == 0L ->
                "~${intervalMinutes / MINUTES_PER_HOUR}h"
            else -> "~${intervalMinutes} min"
        }
    }

    /**
     * Summarizes the outcome of scanning one or more configured folders.
     */
    fun evaluateMultiFolderScan(folders: List<MultiFolderScanInput>): MultiFolderOutcome {
        if (folders.isEmpty()) {
            return MultiFolderOutcome.NO_USABLE_IMAGES
        }
        val accessibleFolders = folders.filter { it.hasPermission }
        if (accessibleFolders.isEmpty()) {
            return MultiFolderOutcome.ALL_PERMISSIONS_LOST
        }
        val totalImages = accessibleFolders.sumOf { it.imageCount }
        return if (totalImages > 0) {
            MultiFolderOutcome.OK
        } else {
            MultiFolderOutcome.NO_USABLE_IMAGES
        }
    }

    /**
     * Flattens scanned pools in folder order while deduplicating repeated items by key.
     */
    fun <T> flattenDistinctPools(pools: List<List<T>>, keySelector: (T) -> String): List<T> {
        val seen = HashSet<String>()
        val combined = ArrayList<T>()
        for (pool in pools) {
            for (item in pool) {
                if (seen.add(keySelector(item))) {
                    combined.add(item)
                }
            }
        }
        return combined
    }

    /**
     * Returns true when a document entry represents a usable image file.
     * Accepts any image MIME type (`image/` prefix) and falls back to common image extensions when
     * the provider omits MIME type or reports `application/octet-stream`.
     */
    fun isUsableImageDocument(mimeType: String?, displayName: String?): Boolean {
        if (mimeType.equals(DIRECTORY_MIME_TYPE, ignoreCase = true)) {
            return false
        }
        if (displayName != null && displayName.startsWith(".")) {
            return false
        }
        if (mimeType != null && mimeType.startsWith("image/", ignoreCase = true)) {
            return true
        }
        val isUnknownMime = mimeType.isNullOrBlank() ||
            mimeType.equals("application/octet-stream", ignoreCase = true)
        if (!isUnknownMime || displayName.isNullOrBlank()) {
            return false
        }
        val ext = displayName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    /**
     * Opens [stream] if non-null, runs [block] inside `use`, and ignores [block]'s return value.
     * Throws [FileNotFoundException] only when [stream] itself is null—preventing Elvis fallbacks
     * from misinterpreting `BitmapFactory.decodeStream(..., inJustDecodeBounds = true)` returning null.
     */
    fun <T : Closeable> useNonNullStream(stream: T?, uriLabel: String, block: (T) -> Any?) {
        val nonNull = stream ?: throw FileNotFoundException("Unable to open $uriLabel")
        nonNull.use { block(it) }
    }

    /**
     * Computes the ordered list of candidate image indices to attempt during a rotation.
     * In sequential mode, starts after [lastIndex] and wraps around.
     * In shuffle mode, randomizes indices and moves [lastIndex] to the end when multiple
     * images exist so the same wallpaper does not repeat back-to-back unless all others fail.
     */
    fun computeCandidateOrder(
        imageCount: Int,
        lastIndex: Int,
        isShuffle: Boolean,
        random: Random = Random.Default
    ): List<Int> {
        require(imageCount > 0) { "imageCount must be positive, got $imageCount" }

        if (!isShuffle) {
            return (1..imageCount).map { attempt ->
                ((lastIndex + attempt) % imageCount + imageCount) % imageCount
            }
        }

        val indices = (0 until imageCount).toMutableList()
        indices.shuffle(random)
        if (imageCount > 1 && lastIndex in 0 until imageCount && indices.first() == lastIndex) {
            indices.removeAt(0)
            indices.add(lastIndex)
        }
        return indices
    }

    /**
     * Resolves the target wallpaper dimensions from physical display bounds, swapping width and
     * height back to the device's natural orientation when the display is rotated 90° or 270°
     * (e.g., if background rotation runs while watching landscape media).
     */
    fun computeTargetDisplaySize(
        displayWidth: Int,
        displayHeight: Int,
        isQuarterTurnRotated: Boolean = false
    ): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0) {
            "Display dimensions must be positive: ${displayWidth}x${displayHeight}"
        }
        return if (isQuarterTurnRotated) {
            displayHeight to displayWidth
        } else {
            displayWidth to displayHeight
        }
    }

    /**
     * Computes the center-crop region in source coordinates and power-of-two sample size
     * for [android.graphics.BitmapRegionDecoder].
     */
    fun computeRegionCropSpec(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): RegionCropSpec {
        require(srcWidth > 0 && srcHeight > 0) {
            "Source dimensions must be positive: ${srcWidth}x${srcHeight}"
        }
        require(targetWidth > 0 && targetHeight > 0) {
            "Target dimensions must be positive: ${targetWidth}x${targetHeight}"
        }

        val targetAspect = targetWidth.toFloat() / targetHeight.toFloat()
        val srcAspect = srcWidth.toFloat() / srcHeight.toFloat()

        val (left, top, right, bottom) = if (srcAspect > targetAspect) {
            val cropW = (srcHeight * targetAspect).roundToInt().coerceIn(1, srcWidth)
            val cropLeft = (srcWidth - cropW) / 2
            listOf(cropLeft, 0, cropLeft + cropW, srcHeight)
        } else {
            val cropH = (srcWidth / targetAspect).roundToInt().coerceIn(1, srcHeight)
            val cropTop = (srcHeight - cropH) / 2
            listOf(0, cropTop, srcWidth, cropTop + cropH)
        }

        val cropW = right - left
        val cropH = bottom - top
        var sampleSize = 1
        while ((cropW / (sampleSize * 2)) >= targetWidth &&
            (cropH / (sampleSize * 2)) >= targetHeight
        ) {
            sampleSize *= 2
        }

        return RegionCropSpec(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            sampleSize = sampleSize
        )
    }

    /**
     * Computes the intermediate target size and centered crop rectangle for ImageDecoder,
     * capping intermediate pixel allocation to [maxIntermediatePixels].
     */
    fun computeCappedDecodeSpec(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        maxIntermediatePixels: Long
    ): CappedDecodeSpec {
        require(srcWidth > 0 && srcHeight > 0) {
            "Source dimensions must be positive: ${srcWidth}x${srcHeight}"
        }
        require(targetWidth > 0 && targetHeight > 0) {
            "Target dimensions must be positive: ${targetWidth}x${targetHeight}"
        }
        require(maxIntermediatePixels > 0L) {
            "maxIntermediatePixels must be positive: $maxIntermediatePixels"
        }

        val coverScale = max(targetWidth.toFloat() / srcWidth, targetHeight.toFloat() / srcHeight)
        var scaledW = (srcWidth * coverScale).roundToInt().coerceAtLeast(targetWidth)
        var scaledH = (srcHeight * coverScale).roundToInt().coerceAtLeast(targetHeight)

        val pixels = scaledW.toLong() * scaledH.toLong()
        if (pixels > maxIntermediatePixels) {
            val downscale = sqrt(maxIntermediatePixels.toDouble() / pixels.toDouble())
            scaledW = (scaledW * downscale).roundToInt().coerceAtLeast(1)
            scaledH = (scaledH * downscale).roundToInt().coerceAtLeast(1)
        }

        val targetAspect = targetWidth.toFloat() / targetHeight.toFloat()
        val scaledAspect = scaledW.toFloat() / scaledH.toFloat()
        val (cropW, cropH) = if (scaledAspect > targetAspect) {
            val h = min(targetHeight, scaledH)
            val w = min(scaledW, (h * targetAspect).roundToInt().coerceAtLeast(1))
            w to h
        } else {
            val w = min(targetWidth, scaledW)
            val h = min(scaledH, (w / targetAspect).roundToInt().coerceAtLeast(1))
            w to h
        }
        val cropLeft = (scaledW - cropW) / 2
        val cropTop = (scaledH - cropH) / 2

        return CappedDecodeSpec(
            scaledWidth = scaledW,
            scaledHeight = scaledH,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropWidth = cropW,
            cropHeight = cropH
        )
    }
}
