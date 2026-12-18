package com.wallcgz.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import kotlin.random.Random

class WallpaperPlannerTest {

    @Test
    fun sequentialOrderStartsAtZeroWhenLastIndexIsMinusOne() {
        val order = WallpaperPlanner.computeCandidateOrder(
            imageCount = 4,
            lastIndex = -1,
            isShuffle = false
        )
        assertEquals(listOf(0, 1, 2, 3), order)
    }

    @Test
    fun sequentialOrderWrapsAroundFromLastIndex() {
        val order = WallpaperPlanner.computeCandidateOrder(
            imageCount = 4,
            lastIndex = 2,
            isShuffle = false
        )
        assertEquals(listOf(3, 0, 1, 2), order)
    }

    @Test
    fun sequentialOrderHandlesShrunkFolder() {
        val order = WallpaperPlanner.computeCandidateOrder(
            imageCount = 3,
            lastIndex = 7,
            isShuffle = false
        )
        assertEquals(listOf(2, 0, 1), order)
    }

    @Test
    fun shuffleOrderContainsAllIndicesAndAvoidsImmediateRepeat() {
        for (seed in 0..25) {
            val order = WallpaperPlanner.computeCandidateOrder(
                imageCount = 5,
                lastIndex = 2,
                isShuffle = true,
                random = Random(seed)
            )
            assertEquals(5, order.size)
            assertEquals(setOf(0, 1, 2, 3, 4), order.toSet())
            assertNotEquals("Seed $seed repeated lastIndex immediately", 2, order.first())
        }
    }

    @Test
    fun shuffleOrderWithSingleImageReturnsZero() {
        val order = WallpaperPlanner.computeCandidateOrder(
            imageCount = 1,
            lastIndex = 0,
            isShuffle = true,
            random = Random(42)
        )
        assertEquals(listOf(0), order)
    }

    @Test(expected = IllegalArgumentException::class)
    fun candidateOrderRejectsZeroImages() {
        WallpaperPlanner.computeCandidateOrder(
            imageCount = 0,
            lastIndex = -1,
            isShuffle = false
        )
    }

    @Test
    fun regionCropSpecCentersPanoramaAndComputesPowerOfTwoSampleSize() {
        val spec = WallpaperPlanner.computeRegionCropSpec(
            srcWidth = 12000,
            srcHeight = 4800,
            targetWidth = 1080,
            targetHeight = 2400
        )

        // Target aspect is 1080/2400 = 0.45 -> crop width = 4800 * 0.45 = 2160
        assertEquals(0, spec.top)
        assertEquals(4800, spec.bottom)
        assertEquals(2160, spec.width)
        assertEquals((12000 - 2160) / 2, spec.left)
        assertEquals(2, spec.sampleSize)
        assertTrue(spec.width / spec.sampleSize >= 1080)
        assertTrue(spec.height / spec.sampleSize >= 2400)
    }

    @Test
    fun regionCropSpecCentersTallImageVertically() {
        val spec = WallpaperPlanner.computeRegionCropSpec(
            srcWidth = 2160,
            srcHeight = 10000,
            targetWidth = 1080,
            targetHeight = 2400
        )

        // Target aspect = 0.45 -> crop height = 2160 / 0.45 = 4800
        assertEquals(0, spec.left)
        assertEquals(2160, spec.right)
        assertEquals(4800, spec.height)
        assertEquals((10000 - 4800) / 2, spec.top)
        assertEquals(2, spec.sampleSize)
    }

    @Test
    fun cappedDecodeSpecCoversAndCropsNormalLandscapeImage() {
        val spec = WallpaperPlanner.computeCappedDecodeSpec(
            srcWidth = 4000,
            srcHeight = 3000,
            targetWidth = 1080,
            targetHeight = 2400,
            maxIntermediatePixels = 16_000_000L
        )

        assertEquals(3200, spec.scaledWidth)
        assertEquals(2400, spec.scaledHeight)
        assertEquals(1060, spec.cropLeft)
        assertEquals(0, spec.cropTop)
        assertEquals(1080, spec.cropWidth)
        assertEquals(2400, spec.cropHeight)
    }

    @Test
    fun cappedDecodeSpecClampsExtremePanoramaToPixelBudget() {
        val cap = 16_000_000L
        val spec = WallpaperPlanner.computeCappedDecodeSpec(
            srcWidth = 20000,
            srcHeight = 2000,
            targetWidth = 1080,
            targetHeight = 2400,
            maxIntermediatePixels = cap
        )

        val actualPixels = spec.scaledWidth.toLong() * spec.scaledHeight.toLong()
        assertTrue(
            "Expected $actualPixels <= $cap (within rounding)",
            actualPixels <= cap + spec.scaledWidth + spec.scaledHeight
        )
        assertTrue(spec.cropWidth in 1..spec.scaledWidth)
        assertTrue(spec.cropHeight in 1..spec.scaledHeight)
        assertTrue(spec.cropLeft >= 0 && spec.cropLeft + spec.cropWidth <= spec.scaledWidth)
        assertTrue(spec.cropTop >= 0 && spec.cropTop + spec.cropHeight <= spec.scaledHeight)
        val expectedAspect = 1080f / 2400f
        val actualAspect = spec.cropWidth.toFloat() / spec.cropHeight.toFloat()
        assertTrue(
            "Expected clamped crop aspect ~$expectedAspect, got $actualAspect (${spec.cropWidth}x${spec.cropHeight})",
            kotlin.math.abs(actualAspect - expectedAspect) < 0.02f
        )
    }

    @Test
    fun cappedDecodeSpecPreservesFullHeightForPortraitPhotoOnTallScreen() {
        val spec = WallpaperPlanner.computeCappedDecodeSpec(
            srcWidth = 3551,
            srcHeight = 5326,
            targetWidth = 1200,
            targetHeight = 2670,
            maxIntermediatePixels = 16_000_000L
        )

        assertEquals(1780, spec.scaledWidth)
        assertEquals(2670, spec.scaledHeight)
        assertEquals(290, spec.cropLeft)
        assertEquals(0, spec.cropTop)
        assertEquals(1200, spec.cropWidth)
        assertEquals(2670, spec.cropHeight)
    }

    @Test
    fun targetDisplaySizeUsesPhysicalDimensionsAndUnrotatesQuarterTurn() {
        assertEquals(
            1200 to 2670,
            WallpaperPlanner.computeTargetDisplaySize(
                displayWidth = 1200,
                displayHeight = 2670,
                isQuarterTurnRotated = false
            )
        )
        assertEquals(
            1200 to 2670,
            WallpaperPlanner.computeTargetDisplaySize(
                displayWidth = 2670,
                displayHeight = 1200,
                isQuarterTurnRotated = true
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun targetDisplaySizeRejectsNonPositiveDimensions() {
        WallpaperPlanner.computeTargetDisplaySize(
            displayWidth = 0,
            displayHeight = 2670,
            isQuarterTurnRotated = false
        )
    }

    @Test
    fun imageFilterAcceptsImageMimeTypesAndKnownExtensionsWithMissingMime() {
        assertTrue(WallpaperPlanner.isUsableImageDocument("image/jpeg", "photo.jpg"))
        assertTrue(WallpaperPlanner.isUsableImageDocument("image/webp", "wall"))
        assertTrue(WallpaperPlanner.isUsableImageDocument(null, "sunset.JPG"))
        assertTrue(WallpaperPlanner.isUsableImageDocument("", "lock.png"))
        assertTrue(WallpaperPlanner.isUsableImageDocument("application/octet-stream", "pano.webp"))
        assertTrue(WallpaperPlanner.isUsableImageDocument("application/octet-stream", "live.heic"))
        assertTrue(WallpaperPlanner.isUsableImageDocument(null, "modern.avif"))
    }

    @Test
    fun imageFilterRejectsDirectoriesHiddenFilesAndNonImages() {
        assertFalse(
            WallpaperPlanner.isUsableImageDocument(
                "vnd.android.document/directory",
                "Wallpapers"
            )
        )
        assertFalse(WallpaperPlanner.isUsableImageDocument("image/jpeg", ".trashed-123-wall.jpg"))
        assertFalse(WallpaperPlanner.isUsableImageDocument("image/png", "._mac_resource.png"))
        assertFalse(WallpaperPlanner.isUsableImageDocument("video/mp4", "clip.mp4"))
        assertFalse(WallpaperPlanner.isUsableImageDocument("application/octet-stream", "notes.txt"))
        assertFalse(WallpaperPlanner.isUsableImageDocument(null, "README"))
    }

    @Test
    fun useNonNullStreamDoesNotThrowWhenBlockReturnsNullAndClosesStream() {
        var closed = false
        val stream = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun close() {
                closed = true
                super.close()
            }
        }

        // Mimics BitmapFactory.decodeStream(..., inJustDecodeBounds = true) returning null
        WallpaperPlanner.useNonNullStream(stream, "content://test/image.jpg") {
            null
        }

        assertTrue("Stream should be closed after useNonNullStream", closed)
    }

    @Test(expected = FileNotFoundException::class)
    fun useNonNullStreamThrowsFileNotFoundWhenStreamIsNull() {
        WallpaperPlanner.useNonNullStream(null, "content://test/missing.jpg") {
            Unit
        }
    }

    @Test
    fun shortIntervalDetectionSplitsBelowFifteenMinutes() {
        assertTrue(WallpaperPlanner.isShortInterval(2L))
        assertTrue(WallpaperPlanner.isShortInterval(14L))
        assertFalse(WallpaperPlanner.isShortInterval(15L))
        assertFalse(WallpaperPlanner.isShortInterval(60L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun shortIntervalRejectsNonPositiveMinutes() {
        WallpaperPlanner.isShortInterval(0L)
    }

    @Test
    fun intervalLabelFormatsMinutesHoursAndDay() {
        assertEquals("~2 min", WallpaperPlanner.formatIntervalLabel(2L))
        assertEquals("~45 min", WallpaperPlanner.formatIntervalLabel(45L))
        assertEquals("~1h", WallpaperPlanner.formatIntervalLabel(60L))
        assertEquals("~12h", WallpaperPlanner.formatIntervalLabel(720L))
        assertEquals("~1 day", WallpaperPlanner.formatIntervalLabel(1440L))
    }

    @Test
    fun evaluateMultiFolderScanAllowsPartialPermissionLossWhenOtherFoldersHaveImages() {
        val outcome = WallpaperPlanner.evaluateMultiFolderScan(
            listOf(
                MultiFolderScanInput(hasPermission = false, imageCount = 0),
                MultiFolderScanInput(hasPermission = true, imageCount = 12)
            )
        )
        assertEquals(MultiFolderOutcome.OK, outcome)
    }

    @Test
    fun evaluateMultiFolderScanReportsAllPermissionsLostWhenNoneAccessible() {
        val outcome = WallpaperPlanner.evaluateMultiFolderScan(
            listOf(
                MultiFolderScanInput(hasPermission = false, imageCount = 0),
                MultiFolderScanInput(hasPermission = false, imageCount = 5)
            )
        )
        assertEquals(MultiFolderOutcome.ALL_PERMISSIONS_LOST, outcome)
    }

    @Test
    fun evaluateMultiFolderScanReportsNoUsableImagesWhenAccessibleFoldersAreEmpty() {
        val outcome = WallpaperPlanner.evaluateMultiFolderScan(
            listOf(
                MultiFolderScanInput(hasPermission = false, imageCount = 0),
                MultiFolderScanInput(hasPermission = true, imageCount = 0)
            )
        )
        assertEquals(MultiFolderOutcome.NO_USABLE_IMAGES, outcome)
    }

    @Test
    fun flattenDistinctPoolsPreservesFolderOrderAndRemovesDuplicateKeys() {
        val combined = WallpaperPlanner.flattenDistinctPools(
            pools = listOf(
                listOf("treeA/a.jpg", "treeA/b.jpg"),
                listOf("treeA/b.jpg", "treeB/c.jpg")
            ),
            keySelector = { it }
        )
        assertEquals(listOf("treeA/a.jpg", "treeA/b.jpg", "treeB/c.jpg"), combined)
    }
}
