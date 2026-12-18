# Wallcgz — Android Native Static Wallpaper Changer

A lightweight Android 15 / HyperOS 3 wallpaper rotator that sets **static** bitmaps via `WallpaperManager` and `WorkManager` so the system launcher keeps its native app-open zoom animations and Recents / Control Center blur (effects typically disabled by Live Wallpaper services).

## Features

- **Static Wallpaper Application (`WallpaperManager`)**: Applies center-cropped static bitmaps with `allowBackup = false` (avoids Google Backup re-uploads on every rotation).
- **Fill (Center-Crop) Scaling**: Preserves each image's original aspect ratio (never stretched or letterboxed), scaling uniformly to cover the device's physical display dimensions in natural orientation (`WindowManager` / display metrics) and passing an explicit full-frame `visibleCropHint` so launchers don't over-crop via inflated scrolling-width hints.
- **Target Screen Choice**: Apply to **Home** (`FLAG_SYSTEM`), **Lock** (`FLAG_LOCK`), or **Both** (`FLAG_SYSTEM | FLAG_LOCK`). Defaults to Home Screen for safest HyperOS Lock Screen clock/depth preservation.
- **Multi-Folder Storage Access Framework (SAF) Scanning**:
  - Pick and manage **multiple** wallpaper folders (`Choose Folder` / `Add Folder` via `ActivityResultContracts.OpenDocumentTree`) with persistable read permissions and per-folder removal.
  - Use **Scan now** to refresh the selected folders' image counts and access status. Open **Auto-scan** to set a recurring background scan of 15 minutes or more. The scan schedule runs independently of wallpaper rotation.
  - Scans each selected folder and nested subfolders (up to 4 levels deep, skipping hidden `.` folders and files) via `DocumentsContract` with `DocumentFile` fallback, then combines images into a deduplicated pool.
  - Matches `image/*` MIME types and common image extensions (`.jpg`, `.jpeg`, `.png`, `.webp`, `.heic`, `.heif`, `.avif`, `.bmp`, `.gif`) even when providers report missing or `application/octet-stream` MIME types.
- **Bounded-Memory Decoding**:
  - Caps intermediate decode memory at 16 MP (`MAX_INTERMEDIATE_PIXELS = 16_000_000L`) using `BitmapRegionDecoder` for oversized panoramas, `ImageDecoder` (`setTargetSize` + `setCrop`), and a sampled `BitmapFactory` fallback.
- **Flexible Rotation Controls**:
  - Rotation intervals: `~2 min` (test mode via chained `OneTimeWorkRequest` timers, bypassing `PeriodicWorkRequest`'s 15-minute minimum), `~1h`, `~2h`, `~4h`, `~6h`, `~12h`, `~1 day`.
  - **Sequential** or **Shuffle** order across all selected folders (shuffle avoids repeating the previous wallpaper back-to-back when multiple images exist).
  - **Change Now** (deduplicated with `ExistingWorkPolicy.KEEP`) and **Pause / Resume**.
- **Material 3 Dynamic Color UI**:
  - Follows system light/dark theme and wallpaper dynamic colors on Android 12+.
  - Displays each folder's name, image count, and access state, typed error banners with failure details, and a direct **Open App Info** shortcut for HyperOS background permissions.

## Project Structure

- [app/src/main/AndroidManifest.xml](app/src/main/AndroidManifest.xml) — Declares `SET_WALLPAPER` permission and `MainActivity`.
- [app/src/main/java/com/wallcgz/app/MainActivity.kt](app/src/main/java/com/wallcgz/app/MainActivity.kt) — Edge-to-edge activity entry point.
- [app/src/main/java/com/wallcgz/app/ui/theme/Theme.kt](app/src/main/java/com/wallcgz/app/ui/theme/Theme.kt) — Material 3 Dynamic Color theme.
- [app/src/main/java/com/wallcgz/app/WallpaperChangerScreen.kt](app/src/main/java/com/wallcgz/app/WallpaperChangerScreen.kt) — Single-screen Compose UI.
- [app/src/main/java/com/wallcgz/app/WallpaperPrefs.kt](app/src/main/java/com/wallcgz/app/WallpaperPrefs.kt) — `Mutex`-synchronized `SharedPreferences` store with `Flow` updates (`observeState`) and monotonic `configVersion`.
- [app/src/main/java/com/wallcgz/app/FolderScanner.kt](app/src/main/java/com/wallcgz/app/FolderScanner.kt) — SAF folder & subfolder image scanner.
- [app/src/main/java/com/wallcgz/app/WallpaperPlanner.kt](app/src/main/java/com/wallcgz/app/WallpaperPlanner.kt) — Pure Kotlin candidate ordering, crop/sample-size math, image document filter, and safe stream helper.
- [app/src/main/java/com/wallcgz/app/WallpaperWorker.kt](app/src/main/java/com/wallcgz/app/WallpaperWorker.kt) — `CoroutineWorker` for bounded-memory decode and wallpaper application.
- [app/src/main/java/com/wallcgz/app/WallpaperScheduler.kt](app/src/main/java/com/wallcgz/app/WallpaperScheduler.kt) — `WorkManager` periodic and manual scheduling helper.
- [app/src/test/java/com/wallcgz/app/WallpaperPlannerTest.kt](app/src/test/java/com/wallcgz/app/WallpaperPlannerTest.kt) — JVM unit tests.
- [android_static_wallpaper_changer_guide.md](android_static_wallpaper_changer_guide.md) — Architecture & implementation guide.

## Build & Test

Requirements: Android SDK (`compileSdk 35`, `targetSdk 35`, `minSdk 28`) and JDK 17 or 21.

Run unit tests and build the debug APK:

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

## HyperOS 3 Setup Notes

HyperOS aggressively throttles background `WorkManager` jobs when the screen is off. After installing the app:

1. Tap **Open App Info** inside the app's **HyperOS 3 Background Setup** card (or open system **App info**).
2. Enable **Background autostart**.
3. Set **Battery saver** to **No restrictions**.
4. Note: Changing **Lock** or **Both** targets via `WallpaperManager` may affect Lock Screen depth or custom clock styles depending on your HyperOS build; **Home** is the safest default.
