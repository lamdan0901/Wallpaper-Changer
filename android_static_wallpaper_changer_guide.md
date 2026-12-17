# Android Native Static Wallpaper Changer (Android 15 / HyperOS 3)

## Why Static Wallpapers Instead of a Live Wallpaper?

Apps like `de.j4velin.wallpaperChanger` lose system blur and zoom animations because they default to running as a **Live Wallpaper (`WallpaperService`)**. On Android 15 and HyperOS 3, the system launcher typically applies its native app-open zoom and Recents/Control Center blur only to **static wallpapers** rendered by Android's built-in `ImageWallpaper`. When a third-party Live Wallpaper takes over the surface, those compositor effects are usually disabled.

Building a **Static Wallpaper Changer** using `WallpaperManager` and `WorkManager` applies real static bitmaps to the Home Screen (`FLAG_SYSTEM`)—or optionally Lock Screen / Both—while preserving system blur and zoom animations. Because HyperOS animation behavior and Lock Screen depth/clock preservation vary by device model, ROM build, and whether Home and Lock Screen share a wallpaper, verify the exact behavior on your target device using the checklist at the end of this guide.

## Core Architecture

| Component | Purpose |
| ----- | ----- |
| **`WallpaperManager`** | Sets a static bitmap on Home (`FLAG_SYSTEM`), Lock (`FLAG_LOCK`), or Both, checks policy/support, and provides target wallpaper dimensions. |
| **`WorkManager`** | Schedules approximate periodic background rotation (`15+` min via `PeriodicWorkRequest`) and a `~2 min` testing mode via self-chaining `OneTimeWorkRequest` jobs. |
| **Storage Access Framework (`DocumentsContract` + `DocumentFile`)** | Scans multiple user-selected folders (including subfolders and extension fallbacks) on Android 15 without legacy storage permissions. |
| **`BitmapRegionDecoder` + `ImageDecoder` + `BitmapFactory`** | Applies Fill (center-crop) scaling capped at 16 MP intermediate decode memory—using sampled region decoding for panoramas, `ImageDecoder`, and a sampled `BitmapFactory` fallback. |
| **`WallpaperPlanner`** | Pure-Kotlin candidate ordering (sequential/shuffle), center-crop/sample-size math, interval helpers, multi-folder pool merging, image document filter, and null-safe bounds stream handling. |

## 1. Manifest Permission

In `AndroidManifest.xml`, add the permission to change the static wallpaper:

```xml
<uses-permission android:name="android.permission.SET_WALLPAPER" />
```

## 2. Shared State & Config Store (`WallpaperPrefs.kt`)

Centralize folder URI persistence, folder display name & image count, rotation mode (`isShuffle`), target screen (`WallpaperTarget`: `HOME`, `LOCK`, `BOTH`), typed error status + detail (`statusDetail`), and a monotonic `configVersion` behind a shared `Mutex`. Both the folder picker and `WallpaperWorker` use this store so a stale worker run from Folder A cannot apply an old image or overwrite Folder B's reset state.

`observeState()` exposes changes as a `Flow` so Compose updates immediately if the worker reports an error while the screen is open.

> **Implementation note:** See [WallpaperPrefs.kt](app/src/main/java/com/wallcgz/app/WallpaperPrefs.kt) for the full app implementation including multi-folder JSON persistence (`FolderEntry` list with automatic migration from legacy single-folder keys), `intervalMinutes`, `isShuffle`, `WallpaperTarget`, and `statusDetail`. The minimal single-folder baseline pattern is shown below:

```kotlin
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class WallpaperStatus {
    OK,
    PERMISSION_LOST,
    NO_USABLE_IMAGES,
    WALLPAPER_DISALLOWED
}

data class WallpaperState(
    val folderUri: Uri?,
    val intervalHours: Long,
    val isPaused: Boolean,
    val status: WallpaperStatus,
    val configVersion: Long
)

object WallpaperPrefs {
    private const val PREFS_NAME = "wp_prefs"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_LAST_INDEX = "last_index"
    private const val KEY_INTERVAL_HOURS = "interval_hours"
    private const val KEY_IS_PAUSED = "is_paused"
    private const val KEY_STATUS = "status"
    private const val KEY_CONFIG_VERSION = "config_version"

    // Shared lock serializing folder changes, wallpaper application, and state updates
    val stateMutex = Mutex()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readState(context: Context): WallpaperState {
        val p = prefs(context)
        val uri = p.getString(KEY_FOLDER_URI, null)?.let(Uri::parse)
        val statusName = p.getString(KEY_STATUS, WallpaperStatus.OK.name)
        val status = runCatching { WallpaperStatus.valueOf(statusName ?: WallpaperStatus.OK.name) }
            .getOrDefault(WallpaperStatus.OK)

        return WallpaperState(
            folderUri = uri,
            intervalHours = p.getLong(KEY_INTERVAL_HOURS, 1L),
            isPaused = p.getBoolean(KEY_IS_PAUSED, false),
            status = status,
            configVersion = p.getLong(KEY_CONFIG_VERSION, 0L)
        )
    }

    fun observeState(context: Context): Flow<WallpaperState> = callbackFlow {
        val p = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(readState(context))
        }
        trySend(readState(context))
        p.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    suspend fun saveFolderUri(context: Context, uri: Uri) = stateMutex.withLock {
        val p = prefs(context)
        val nextVersion = p.getLong(KEY_CONFIG_VERSION, 0L) + 1L
        p.edit()
            .putString(KEY_FOLDER_URI, uri.toString())
            .putInt(KEY_LAST_INDEX, -1)
            .putString(KEY_STATUS, WallpaperStatus.OK.name)
            .putLong(KEY_CONFIG_VERSION, nextVersion)
            .apply()
    }

    fun getLastIndex(context: Context): Int =
        prefs(context).getInt(KEY_LAST_INDEX, -1)

    fun setLastIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(KEY_LAST_INDEX, index).apply()
    }

    fun setIntervalHours(context: Context, hours: Long) {
        prefs(context).edit().putLong(KEY_INTERVAL_HOURS, hours).apply()
    }

    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_PAUSED, paused).apply()
    }

    fun setStatus(context: Context, status: WallpaperStatus) {
        prefs(context).edit().putString(KEY_STATUS, status.name).apply()
    }

    fun getConfigVersion(context: Context): Long =
        prefs(context).getLong(KEY_CONFIG_VERSION, 0L)
}
```

## 3. Background Worker (`WallpaperWorker.kt`)

This worker handles the key reliability, memory, and concurrency edge cases:

* **Race-safe folder switching:** Snapshots `(folderUri, configVersion)` before decoding, then acquires `WallpaperPrefs.stateMutex` before applying the wallpaper and committing `last_index` or status. If `configVersion` changed while decoding, the stale bitmap is recycled and discarded.
* **Bounded peak decode memory:** Checks image dimensions first. If scaling to cover the target would exceed `MAX_INTERMEDIATE_PIXELS` (e.g., an ultra-wide panorama), it uses `BitmapRegionDecoder` with `inSampleSize` to decode only the center-crop region. If region decoding is unsupported for that format, it falls back to `ImageDecoder` with the intermediate dimensions clamped to the pixel budget.
* **No infinite retries on permanent failures:** Verifies `isWallpaperSupported()` and `isSetWallpaperAllowed()` up front, skips `FileNotFoundException` and `ImageDecoder.DecodeException` files, surfaces `NO_USABLE_IMAGES` or `PERMISSION_LOST` when appropriate, and caps transient `IOException` / `setBitmap() == 0` retries using `runAttemptCount`.

```kotlin
import android.app.WallpaperManager
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.withLock
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class WallpaperWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val MAX_RETRIES = 3
        // ~16 MP intermediate cap (~64 MiB in ARGB_8888) to prevent OOM on panoramas
        private const val MAX_INTERMEDIATE_PIXELS = 16_000_000L
    }

    override suspend fun doWork(): Result {
        val wallpaperManager = WallpaperManager.getInstance(context)
        if (!wallpaperManager.isWallpaperSupported || !wallpaperManager.isSetWallpaperAllowed) {
            WallpaperPrefs.stateMutex.withLock {
                WallpaperPrefs.setStatus(context, WallpaperStatus.WALLPAPER_DISALLOWED)
            }
            return Result.failure()
        }

        // Snapshot configuration under lock
        val (folderUri, snapshotVersion, startIndex) = WallpaperPrefs.stateMutex.withLock {
            val state = WallpaperPrefs.readState(context)
            Triple(state.folderUri, state.configVersion, WallpaperPrefs.getLastIndex(context))
        }

        if (folderUri == null) return Result.failure()

        val folder = DocumentFile.fromTreeUri(context, folderUri)
        if (folder == null || !folder.exists() || !folder.canRead()) {
            commitStatusIfCurrent(snapshotVersion, WallpaperStatus.PERMISSION_LOST)
            return Result.failure()
        }

        val images = folder.listFiles()
            .filter { it.isFile && it.type?.startsWith("image/") == true }
            .sortedBy { it.name }

        if (images.isEmpty()) {
            commitStatusIfCurrent(snapshotVersion, WallpaperStatus.NO_USABLE_IMAGES)
            return Result.failure()
        }

        val (targetW, targetH) = getTargetDimensions(wallpaperManager)

        for (attempt in 1..images.size) {
            // Abort early if the user switched folders while we were iterating
            if (WallpaperPrefs.getConfigVersion(context) != snapshotVersion) {
                return Result.success()
            }

            val candidateIndex = (startIndex + attempt) % images.size
            val candidateUri = images[candidateIndex].uri
            var bitmap: Bitmap? = null

            try {
                bitmap = decodeBoundedCenterCrop(candidateUri, targetW, targetH)
                    ?: continue // Unreadable image: skip to next

                // Serialize wallpaper application + index commit with folder changes
                val applyResult = WallpaperPrefs.stateMutex.withLock {
                    if (WallpaperPrefs.getConfigVersion(context) != snapshotVersion) {
                        // Folder changed while decoding; discard stale bitmap
                        return@withLock Result.success()
                    }

                    val wallpaperId = wallpaperManager.setBitmap(
                        bitmap,
                        null,
                        false, // allowBackup = false (avoids Google Backup re-uploads)
                        WallpaperManager.FLAG_SYSTEM
                    )

                    if (wallpaperId > 0) {
                        WallpaperPrefs.setLastIndex(context, candidateIndex)
                        WallpaperPrefs.setStatus(context, WallpaperStatus.OK)
                        Result.success()
                    } else {
                        retryOrFail()
                    }
                }
                return applyResult
            } catch (e: FileNotFoundException) {
                // File was removed or moved since listFiles(): skip to next
                continue
            } catch (e: ImageDecoder.DecodeException) {
                // Corrupt or unsupported image format: skip to next
                continue
            } catch (e: SecurityException) {
                commitStatusIfCurrent(snapshotVersion, WallpaperStatus.PERMISSION_LOST)
                return Result.failure()
            } catch (e: IOException) {
                // Transient I/O error: retry up to MAX_RETRIES
                return retryOrFail()
            } finally {
                bitmap?.recycle()
            }
        }

        // Every file in the folder was missing or failed to decode
        commitStatusIfCurrent(snapshotVersion, WallpaperStatus.NO_USABLE_IMAGES)
        return Result.failure()
    }

    private suspend fun commitStatusIfCurrent(expectedVersion: Long, status: WallpaperStatus) {
        WallpaperPrefs.stateMutex.withLock {
            if (WallpaperPrefs.getConfigVersion(context) == expectedVersion) {
                WallpaperPrefs.setStatus(context, status)
            }
        }
    }

    private fun retryOrFail(): Result =
        if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()

    private fun decodeBoundedCenterCrop(uri: Uri, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // IMPORTANT: Do NOT chain `openInputStream(uri)?.use { decodeStream(..., bounds) } ?: throw ...`
        // because `BitmapFactory.decodeStream` returns `null` when `inJustDecodeBounds = true`,
        // which would falsely trigger the Elvis `?: throw` on every image.
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("Unable to open $uri")
        inputStream.use { stream ->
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
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height

            val coverScale = max(targetW.toFloat() / w, targetH.toFloat() / h)
            var scaledW = (w * coverScale).roundToInt().coerceAtLeast(targetW)
            var scaledH = (h * coverScale).roundToInt().coerceAtLeast(targetH)

            val pixels = scaledW.toLong() * scaledH.toLong()
            if (pixels > MAX_INTERMEDIATE_PIXELS) {
                val downscale = sqrt(MAX_INTERMEDIATE_PIXELS.toDouble() / pixels.toDouble())
                scaledW = (scaledW * downscale).roundToInt().coerceAtLeast(1)
                scaledH = (scaledH * downscale).roundToInt().coerceAtLeast(1)
            }

            decoder.setTargetSize(scaledW, scaledH)

            val cropW = min(targetW, scaledW)
            val cropH = min(targetH, scaledH)
            val cropLeft = (scaledW - cropW) / 2
            val cropTop = (scaledH - cropH) / 2
            decoder.setCrop(Rect(cropLeft, cropTop, cropLeft + cropW, cropTop + cropH))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    private fun decodeViaRegionDecoder(
        uri: Uri,
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        // Compute the center-crop rect in source coordinates matching target aspect ratio
        val targetAspect = targetW.toFloat() / targetH.toFloat()
        val srcAspect = srcW.toFloat() / srcH.toFloat()

        val cropRect = if (srcAspect > targetAspect) {
            val cropW = (srcH * targetAspect).roundToInt().coerceIn(1, srcW)
            val left = (srcW - cropW) / 2
            Rect(left, 0, left + cropW, srcH)
        } else {
            val cropH = (srcW / targetAspect).roundToInt().coerceIn(1, srcH)
            val top = (srcH - cropH) / 2
            Rect(0, top, srcW, top + cropH)
        }

        var sampleSize = 1
        while ((cropRect.width() / (sampleSize * 2)) >= targetW &&
            (cropRect.height() / (sampleSize * 2)) >= targetH
        ) {
            sampleSize *= 2
        }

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
                        inSampleSize = sampleSize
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
```

## 4. Scheduler Helper (`WallpaperScheduler.kt`)

An interval of **15+ minutes** (`1h`, `2h`, `4h`, `6h`, `12h`, `1 day`) uses `PeriodicWorkRequest` (`ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE`). For the **`~2 min` testing option**, Android's `PeriodicWorkRequest` 15-minute minimum would silently clamp shorter periods, so [WallpaperScheduler.kt](app/src/main/java/com/wallcgz/app/WallpaperScheduler.kt) schedules a delayed `OneTimeWorkRequest` (`KEY_CHAIN_SHORT_INTERVAL = true`) and [WallpaperWorker.kt](app/src/main/java/com/wallcgz/app/WallpaperWorker.kt) chains the next 2-minute tick upon success when not paused.

* Uses `ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE` with `setInitialDelay` so changing the interval resets the countdown from "now" rather than firing immediately if the interval was shortened.
* Deduplicates manual **Change Now** taps using `enqueueUniqueWork` with `ExistingWorkPolicy.KEEP`.

Minimal hourly baseline snippet:

```kotlin
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object WallpaperScheduler {
    private const val PERIODIC_WORK_NAME = "periodic_wallpaper_changer"
    private const val MANUAL_WORK_NAME = "manual_wallpaper_change"

    fun scheduleHourly(
        context: Context,
        intervalHours: Long,
        changeImmediately: Boolean = false
    ) {
        val safeHours = intervalHours.coerceAtLeast(1L)

        val requestBuilder = PeriodicWorkRequestBuilder<WallpaperWorker>(
            repeatInterval = safeHours,
            repeatIntervalTimeUnit = TimeUnit.HOURS
        )

        if (!changeImmediately) {
            requestBuilder.setInitialDelay(safeHours, TimeUnit.HOURS)
        }

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
            requestBuilder.build()
        )
        WallpaperPrefs.setIntervalHours(context, safeHours)
        WallpaperPrefs.setPaused(context, false)
    }

    fun changeNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<WallpaperWorker>().build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            MANUAL_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun pause(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME)
        WallpaperPrefs.setPaused(context, true)
    }

    fun resume(context: Context) {
        val savedHours = WallpaperPrefs.readState(context).intervalHours
        scheduleHourly(context, savedHours, changeImmediately = false)
    }
}
```

## 5. Setup & Interval Picker UI (Jetpack Compose)

This screen observes `WallpaperPrefs.observeState(context)` reactively so background worker errors (`PERMISSION_LOST`, `NO_USABLE_IMAGES`, `WALLPAPER_DISALLOWED`) appear immediately while the screen is open, and saves newly selected folders through `WallpaperPrefs.saveFolderUri()` so they synchronize with any running worker.

In the app implementation ([WallpaperChangerScreen.kt](app/src/main/java/com/wallcgz/app/WallpaperChangerScreen.kt), [WallpaperPrefs.kt](app/src/main/java/com/wallcgz/app/WallpaperPrefs.kt), [WallpaperScheduler.kt](app/src/main/java/com/wallcgz/app/WallpaperScheduler.kt), and [Theme.kt](app/src/main/java/com/wallcgz/app/ui/theme/Theme.kt)), the app extends the baseline above with:
- **Multiple Wallpaper Folders**: Users can add multiple SAF folders (`Add Folder`) and remove individual folders cleanly; `WallpaperWorker` scans all permitted folders into a combined deduplicated pool and tracks per-folder permission health.
- **2-Minute Test Interval (`~2 min`)**: Because Android `WorkManager` enforces a 15-minute minimum on `PeriodicWorkRequest`, intervals under 15 minutes are scheduled using self-chaining `OneTimeWorkRequest` jobs (`WallpaperScheduler.scheduleNextShortIntervalIfActive`).
- **Material 3 Dynamic Color** theming following system light/dark mode.
- **Per-folder display names & image counts** (refreshed automatically via `LifecycleResumeEffect`).
- **Shuffle vs. Sequential** order toggle.
- **Target screen selector** (**Home** / **Lock** / **Both**) with a HyperOS Lock Screen note when non-Home targets are chosen.
- **HyperOS 3 Background Setup** card with a direct **Open App Info** shortcut (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`).

Minimal baseline screen reference:

```kotlin
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WallpaperChangerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val presets = listOf(1L, 2L, 4L, 6L, 12L, 24L)

    val state by remember(context) { WallpaperPrefs.observeState(context) }
        .collectAsState(initial = WallpaperPrefs.readState(context))

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            scope.launch {
                WallpaperPrefs.saveFolderUri(context, uri)
                if (!state.isPaused) {
                    WallpaperScheduler.scheduleHourly(context, state.intervalHours)
                }
            }
        }
    }

    val isConfigured = state.folderUri != null &&
        state.status != WallpaperStatus.PERMISSION_LOST &&
        state.status != WallpaperStatus.WALLPAPER_DISALLOWED

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Wallpaper Folder", style = MaterialTheme.typography.titleMedium)

        when {
            state.status == WallpaperStatus.PERMISSION_LOST -> {
                Text(
                    text = "Folder access was lost. Please select your wallpaper folder again.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            state.status == WallpaperStatus.NO_USABLE_IMAGES -> {
                Text(
                    text = "No usable images were found in the selected folder.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            state.status == WallpaperStatus.WALLPAPER_DISALLOWED -> {
                Text(
                    text = "Changing the wallpaper is disabled on this device or profile.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            state.folderUri != null -> {
                Text("Folder selected", style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                Text("No folder selected yet", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Button(onClick = { folderPicker.launch(null) }) {
            Text(if (state.folderUri == null) "Choose Folder" else "Change Folder")
        }

        HorizontalDivider()

        Text(
            text = "Approximate rotation interval:",
            style = MaterialTheme.typography.titleMedium
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            presets.forEach { hours ->
                FilterChip(
                    enabled = isConfigured,
                    selected = state.intervalHours == hours,
                    onClick = { WallpaperScheduler.scheduleHourly(context, hours) },
                    label = { Text(if (hours == 24L) "~1 day" else "~${hours}h") }
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                enabled = isConfigured,
                onClick = { WallpaperScheduler.changeNow(context) }
            ) {
                Text("Change Now")
            }

            OutlinedButton(
                enabled = isConfigured,
                onClick = {
                    if (state.isPaused) {
                        WallpaperScheduler.resume(context)
                    } else {
                        WallpaperScheduler.pause(context)
                    }
                }
            ) {
                Text(if (state.isPaused) "Resume" else "Pause")
            }
        }

        if (isConfigured) {
            Text(
                text = if (state.isPaused) {
                    "Status: Paused"
                } else {
                    "Status: Active (every ~${state.intervalHours}h)"
                },
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
```

## 6. HyperOS 3 & Android 15 Notes

* **On-device verification checklist:** Because Xiaomi's animation and Lock Screen behavior varies by model and HyperOS build, test the following on your device before relying on it:
  1. Apply a test image through Xiaomi's built-in Wallpaper Picker and observe app-open/close zoom, Recents blur, and Control Center blur.
  2. Apply the same image via `Change Now` (`setBitmap(..., FLAG_SYSTEM)`) and compare those animations side by side.
  3. Test both configurations: when Home Screen and Lock Screen share the same wallpaper, and when they use separate wallpapers—confirming whether your Lock Screen clock style and depth effect remain intact.
* **Why `allowBackup = false` matters:** Setting `allowBackup = false` in `setBitmap()` prevents Android's Google Backup from re-uploading a new wallpaper to Google Drive on every rotation.
* **Fill (Center-Crop) Scaling Behavior:** Every decode path in [WallpaperWorker.kt](app/src/main/java/com/wallcgz/app/WallpaperWorker.kt) and [WallpaperPlanner.kt](app/src/main/java/com/wallcgz/app/WallpaperPlanner.kt) fills the target dimensions (`desiredMinimumWidth × desiredMinimumHeight`, falling back to `displayMetrics`) using uniform scaling plus center-cropping—preserving aspect ratio without stretching or letterboxing.
* **HyperOS background restrictions:** HyperOS aggressively throttles `WorkManager` jobs when the screen is off. After installing the app, go to **App info** on the phone, enable **Background autostart**, and set **Battery saver** to **No restrictions**.
* **Approximate timing windows:** `WorkManager` batches background work to save battery, and Doze mode can defer execution while the screen is off. Treat the presets as approximate intervals rather than exact timers. Passing a `flexTimeInterval` narrows scheduling eligibility, but Android may still defer execution during deep Doze.
* **Real-world SAF & Decode Pitfalls Fixed in This Repo:**
  * **Never chain `openInputStream(uri)?.use { BitmapFactory.decodeStream(..., bounds) } ?: throw`:** With `inJustDecodeBounds = true`, `BitmapFactory.decodeStream` returns `null` by design, causing `?: throw FileNotFoundException` to fire even when the stream opened cleanly. Check `openInputStream(uri) ?: throw` separately (see `WallpaperPlanner.useNonNullStream`).
  * **SAF MIME & subfolder quirks:** Some document providers omit `COLUMN_MIME_TYPE` or report `application/octet-stream`, causing `DocumentFile.isFile` / `type?.startsWith("image/")` to skip valid images, and folders containing nested albums return 0 images without traversal. [FolderScanner.kt](app/src/main/java/com/wallcgz/app/FolderScanner.kt) queries `DocumentsContract.buildChildDocumentsUriUsingTree` across up to 4 subfolder levels and falls back to extension matching while ignoring hidden `.` entries.