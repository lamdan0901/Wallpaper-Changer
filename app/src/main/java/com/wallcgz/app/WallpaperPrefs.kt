package com.wallcgz.app

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

enum class WallpaperStatus {
    OK,
    PERMISSION_LOST,
    NO_USABLE_IMAGES,
    WALLPAPER_DISALLOWED
}

enum class WallpaperTarget(val label: String, val flags: Int) {
    HOME("Home", WallpaperManager.FLAG_SYSTEM),
    LOCK("Lock", WallpaperManager.FLAG_LOCK),
    BOTH("Both", WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
}

data class FolderEntry(
    val uri: Uri,
    val name: String,
    val imageCount: Int = 0,
    val hasPermission: Boolean = true
)

data class WallpaperState(
    val folders: List<FolderEntry>,
    val intervalMinutes: Long,
    val isPaused: Boolean,
    val isShuffle: Boolean,
    val target: WallpaperTarget,
    val status: WallpaperStatus,
    val statusDetail: String?,
    val configVersion: Long,
    val autoScanIntervalMinutes: Int?,
    val lastFolderScanMillis: Long?
) {
    val totalImageCount: Int
        get() = folders.filter { it.hasPermission }.sumOf { it.imageCount }
}

object WallpaperPrefs {
    private const val PREFS_NAME = "wp_prefs"
    private const val KEY_FOLDERS_JSON = "folders_json"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_FOLDER_NAME = "folder_name"
    private const val KEY_IMAGE_COUNT = "image_count"
    private const val KEY_LAST_INDEX = "last_index"
    private const val KEY_INTERVAL_MINUTES = "interval_minutes"
    private const val KEY_INTERVAL_HOURS = "interval_hours"
    private const val KEY_IS_PAUSED = "is_paused"
    private const val KEY_IS_SHUFFLE = "is_shuffle"
    private const val KEY_TARGET = "target_screen"
    private const val KEY_STATUS = "status"
    private const val KEY_STATUS_DETAIL = "status_detail"
    private const val KEY_CONFIG_VERSION = "config_version"
    private const val KEY_AUTO_SCAN_INTERVAL_MINUTES = "auto_scan_interval_minutes"
    private const val KEY_LAST_FOLDER_SCAN_MILLIS = "last_folder_scan_millis"

    private const val DEFAULT_INTERVAL_MINUTES = 60L

    // Shared lock serializing folder changes, wallpaper application, and state updates
    val stateMutex = Mutex()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readState(context: Context): WallpaperState {
        val p = prefs(context)
        val statusName = p.getString(KEY_STATUS, WallpaperStatus.OK.name)
        val status = runCatching { WallpaperStatus.valueOf(statusName ?: WallpaperStatus.OK.name) }
            .getOrDefault(WallpaperStatus.OK)
        val targetName = p.getString(KEY_TARGET, WallpaperTarget.HOME.name)
        val target = runCatching { WallpaperTarget.valueOf(targetName ?: WallpaperTarget.HOME.name) }
            .getOrDefault(WallpaperTarget.HOME)

        val folders = readFoldersLocked(p, status)
        val intervalMinutes = if (p.contains(KEY_INTERVAL_MINUTES)) {
            p.getLong(KEY_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES).coerceAtLeast(1L)
        } else if (p.contains(KEY_INTERVAL_HOURS)) {
            (p.getLong(KEY_INTERVAL_HOURS, 1L) * 60L).coerceAtLeast(1L)
        } else {
            DEFAULT_INTERVAL_MINUTES
        }

        return WallpaperState(
            folders = folders,
            intervalMinutes = intervalMinutes,
            isPaused = p.getBoolean(KEY_IS_PAUSED, false),
            isShuffle = p.getBoolean(KEY_IS_SHUFFLE, false),
            target = target,
            status = status,
            statusDetail = p.getString(KEY_STATUS_DETAIL, null),
            configVersion = p.getLong(KEY_CONFIG_VERSION, 0L),
            autoScanIntervalMinutes = p.getInt(KEY_AUTO_SCAN_INTERVAL_MINUTES, 0)
                .takeIf { it >= WallpaperPlanner.MIN_PERIODIC_INTERVAL_MINUTES },
            lastFolderScanMillis = p.getLong(KEY_LAST_FOLDER_SCAN_MILLIS, 0L).takeIf { it > 0L }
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

    suspend fun addOrUpdateFolder(
        context: Context,
        entry: FolderEntry
    ) = stateMutex.withLock {
        val p = prefs(context)
        val currentStatus = readStatus(p)
        val existing = readFoldersLocked(p, currentStatus).toMutableList()
        val existingIndex = existing.indexOfFirst { it.uri == entry.uri }
        if (existingIndex >= 0) {
            existing[existingIndex] = entry
        } else {
            existing.add(entry)
        }

        val outcome = evaluateOutcome(existing)
        val nextStatus = when (outcome) {
            MultiFolderOutcome.ALL_PERMISSIONS_LOST -> WallpaperStatus.PERMISSION_LOST
            MultiFolderOutcome.NO_USABLE_IMAGES -> WallpaperStatus.NO_USABLE_IMAGES
            MultiFolderOutcome.OK -> WallpaperStatus.OK
        }
        val nextVersion = p.getLong(KEY_CONFIG_VERSION, 0L) + 1L

        val editor = p.edit()
            .putString(KEY_FOLDERS_JSON, encodeFoldersJson(existing))
            .remove(KEY_FOLDER_URI)
            .remove(KEY_FOLDER_NAME)
            .remove(KEY_IMAGE_COUNT)
            .putInt(KEY_LAST_INDEX, -1)
            .putString(KEY_STATUS, nextStatus.name)
            .remove(KEY_STATUS_DETAIL)
            .remove(KEY_LAST_FOLDER_SCAN_MILLIS)
            .putLong(KEY_CONFIG_VERSION, nextVersion)
        editor.apply()
    }

    suspend fun removeFolder(
        context: Context,
        uri: Uri
    ): List<FolderEntry> = stateMutex.withLock {
        val p = prefs(context)
        val currentStatus = readStatus(p)
        val updated = readFoldersLocked(p, currentStatus).filterNot { it.uri == uri }

        try {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Permission may already be revoked or not persisted
        }

        val nextStatus = if (updated.isEmpty()) {
            WallpaperStatus.OK
        } else {
            when (evaluateOutcome(updated)) {
                MultiFolderOutcome.ALL_PERMISSIONS_LOST -> WallpaperStatus.PERMISSION_LOST
                MultiFolderOutcome.NO_USABLE_IMAGES -> WallpaperStatus.NO_USABLE_IMAGES
                MultiFolderOutcome.OK -> WallpaperStatus.OK
            }
        }
        val nextVersion = p.getLong(KEY_CONFIG_VERSION, 0L) + 1L

        p.edit()
            .putString(KEY_FOLDERS_JSON, encodeFoldersJson(updated))
            .remove(KEY_FOLDER_URI)
            .remove(KEY_FOLDER_NAME)
            .remove(KEY_IMAGE_COUNT)
            .putInt(KEY_LAST_INDEX, -1)
            .putString(KEY_STATUS, nextStatus.name)
            .remove(KEY_STATUS_DETAIL)
            .remove(KEY_LAST_FOLDER_SCAN_MILLIS)
            .putLong(KEY_CONFIG_VERSION, nextVersion)
            .apply()

        updated
    }

    suspend fun updateFoldersSnapshot(
        context: Context,
        expectedVersion: Long,
        updatedFolders: List<FolderEntry>,
        outcome: MultiFolderOutcome
    ): Boolean = stateMutex.withLock {
        val p = prefs(context)
        if (p.getLong(KEY_CONFIG_VERSION, 0L) != expectedVersion) return@withLock false

        val currentStatus = readStatus(p)
        val editor = p.edit()
            .putString(KEY_FOLDERS_JSON, encodeFoldersJson(updatedFolders))
            .putLong(KEY_LAST_FOLDER_SCAN_MILLIS, System.currentTimeMillis())
            .remove(KEY_FOLDER_URI)
            .remove(KEY_FOLDER_NAME)
            .remove(KEY_IMAGE_COUNT)

        if (currentStatus != WallpaperStatus.WALLPAPER_DISALLOWED) {
            when (outcome) {
                MultiFolderOutcome.ALL_PERMISSIONS_LOST -> {
                    editor.putString(KEY_STATUS, WallpaperStatus.PERMISSION_LOST.name)
                    editor.remove(KEY_STATUS_DETAIL)
                }
                MultiFolderOutcome.NO_USABLE_IMAGES -> {
                    editor.putString(KEY_STATUS, WallpaperStatus.NO_USABLE_IMAGES.name)
                    editor.remove(KEY_STATUS_DETAIL)
                }
                MultiFolderOutcome.OK -> {
                    if (currentStatus == WallpaperStatus.NO_USABLE_IMAGES ||
                        currentStatus == WallpaperStatus.PERMISSION_LOST
                    ) {
                        editor.putString(KEY_STATUS, WallpaperStatus.OK.name)
                        editor.remove(KEY_STATUS_DETAIL)
                    }
                }
            }
        }
        editor.apply()
        true
    }

    fun setAutoScanInterval(context: Context, minutes: Int?) {
        require(minutes == null || minutes >= WallpaperPlanner.MIN_PERIODIC_INTERVAL_MINUTES)
        val editor = prefs(context).edit()
        if (minutes == null) {
            editor.remove(KEY_AUTO_SCAN_INTERVAL_MINUTES)
        } else {
            editor.putInt(KEY_AUTO_SCAN_INTERVAL_MINUTES, minutes)
        }
        editor.apply()
    }

    fun getLastIndex(context: Context): Int =
        prefs(context).getInt(KEY_LAST_INDEX, -1)

    fun setLastIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(KEY_LAST_INDEX, index).apply()
    }

    fun setIntervalMinutes(context: Context, minutes: Long) {
        prefs(context).edit()
            .putLong(KEY_INTERVAL_MINUTES, minutes.coerceAtLeast(1L))
            .remove(KEY_INTERVAL_HOURS)
            .apply()
    }

    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_PAUSED, paused).apply()
    }

    fun setShuffle(context: Context, shuffle: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_SHUFFLE, shuffle).apply()
    }

    fun setTarget(context: Context, target: WallpaperTarget) {
        prefs(context).edit().putString(KEY_TARGET, target.name).apply()
    }

    fun setStatus(context: Context, status: WallpaperStatus, detail: String? = null) {
        val editor = prefs(context).edit().putString(KEY_STATUS, status.name)
        if (detail != null) {
            editor.putString(KEY_STATUS_DETAIL, detail)
        } else {
            editor.remove(KEY_STATUS_DETAIL)
        }
        editor.apply()
    }

    fun getConfigVersion(context: Context): Long =
        prefs(context).getLong(KEY_CONFIG_VERSION, 0L)

    private fun readStatus(p: SharedPreferences): WallpaperStatus {
        val statusName = p.getString(KEY_STATUS, WallpaperStatus.OK.name)
        return runCatching { WallpaperStatus.valueOf(statusName ?: WallpaperStatus.OK.name) }
            .getOrDefault(WallpaperStatus.OK)
    }

    private fun evaluateOutcome(folders: List<FolderEntry>): MultiFolderOutcome =
        WallpaperPlanner.evaluateMultiFolderScan(
            folders.map {
                MultiFolderScanInput(hasPermission = it.hasPermission, imageCount = it.imageCount)
            }
        )

    private fun readFoldersLocked(
        p: SharedPreferences,
        currentStatus: WallpaperStatus
    ): List<FolderEntry> {
        if (p.contains(KEY_FOLDERS_JSON)) {
            return parseFoldersJson(p.getString(KEY_FOLDERS_JSON, "[]"))
        }
        val legacyUri = p.getString(KEY_FOLDER_URI, null)?.let(Uri::parse) ?: return emptyList()
        return listOf(
            FolderEntry(
                uri = legacyUri,
                name = p.getString(KEY_FOLDER_NAME, null) ?: "Selected folder",
                imageCount = p.getInt(KEY_IMAGE_COUNT, 0),
                hasPermission = currentStatus != WallpaperStatus.PERMISSION_LOST
            )
        )
    }

    private fun parseFoldersJson(raw: String?): List<FolderEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        val entries = ArrayList<FolderEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val uriStr = obj.optString("uri", "")
            if (uriStr.isBlank()) continue
            entries.add(
                FolderEntry(
                    uri = Uri.parse(uriStr),
                    name = obj.optString("name", "Selected folder").ifBlank { "Selected folder" },
                    imageCount = obj.optInt("imageCount", 0),
                    hasPermission = obj.optBoolean("hasPermission", true)
                )
            )
        }
        return entries
    }

    private fun encodeFoldersJson(folders: List<FolderEntry>): String {
        val array = JSONArray()
        for (folder in folders) {
            val obj = JSONObject()
            obj.put("uri", folder.uri.toString())
            obj.put("name", folder.name)
            obj.put("imageCount", folder.imageCount)
            obj.put("hasPermission", folder.hasPermission)
            array.put(obj)
        }
        return array.toString()
    }
}
