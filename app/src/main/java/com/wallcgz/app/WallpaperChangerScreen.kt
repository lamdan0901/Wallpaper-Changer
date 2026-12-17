package com.wallcgz.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun WallpaperChangerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val presets = remember { listOf(2L, 60L, 120L, 240L, 360L, 720L, 1440L) }

    val state by remember(context) { WallpaperPrefs.observeState(context) }
        .collectAsState(initial = WallpaperPrefs.readState(context))

    val isManualRunning by remember(context) {
        WallpaperScheduler.observeManualChangeInProgress(context)
    }.collectAsState(initial = false)

    val isManualScanRunning by remember(context) {
        WallpaperScheduler.observeManualFolderScanInProgress(context)
    }.collectAsState(initial = false)

    LifecycleResumeEffect(state.configVersion) {
        val job = scope.launch { FolderScanner.scanConfiguredFolders(context) }
        onPauseOrDispose { job.cancel() }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            scope.launch {
                val entry = withContext(Dispatchers.IO) {
                    when (val scanResult = FolderScanner.scan(context, uri)) {
                        is FolderScanResult.Success -> FolderEntry(
                            uri = uri,
                            name = scanResult.folderName,
                            imageCount = scanResult.images.size,
                            hasPermission = true
                        )
                        is FolderScanResult.PermissionLost -> FolderEntry(
                            uri = uri,
                            name = uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
                                ?: "Selected folder",
                            imageCount = 0,
                            hasPermission = false
                        )
                    }
                }
                WallpaperPrefs.addOrUpdateFolder(context, entry)
                WallpaperScheduler.syncFolderScanSchedule(context)
                val latestState = WallpaperPrefs.readState(context)
                if (!latestState.isPaused && latestState.folders.any { it.hasPermission }) {
                    WallpaperScheduler.schedule(context, latestState.intervalMinutes)
                }
            }
        }
    }

    val isConfigured = state.folders.any { it.hasPermission } &&
        state.status != WallpaperStatus.WALLPAPER_DISALLOWED

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Wallcgz") }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            FolderSectionCard(
                state = state,
                isManualScanRunning = isManualScanRunning,
                onAddFolder = { folderPicker.launch(null) },
                onScanNow = { WallpaperScheduler.scanFoldersNow(context) },
                onSetAutoScan = { minutes ->
                    WallpaperPrefs.setAutoScanInterval(context, minutes)
                    WallpaperScheduler.syncFolderScanSchedule(context)
                },
                onRemoveFolder = { folderUri ->
                    scope.launch {
                        val remaining = WallpaperPrefs.removeFolder(context, folderUri)
                        if (remaining.isEmpty()) {
                            WallpaperScheduler.cancelScheduledRotations(context)
                            WallpaperScheduler.syncFolderScanSchedule(context)
                        }
                    }
                }
            )

            ScheduleAndControlsCard(
                state = state,
                presets = presets,
                isConfigured = isConfigured,
                isManualRunning = isManualRunning,
                onSelectInterval = { minutes ->
                    WallpaperScheduler.schedule(context, minutes)
                },
                onToggleShuffle = { enabled ->
                    WallpaperPrefs.setShuffle(context, enabled)
                },
                onSelectTarget = { target ->
                    WallpaperPrefs.setTarget(context, target)
                },
                onChangeNow = {
                    WallpaperScheduler.changeNow(context)
                },
                onTogglePause = {
                    if (state.isPaused) {
                        WallpaperScheduler.resume(context)
                    } else {
                        WallpaperScheduler.pause(context)
                    }
                }
            )

            HyperOsSetupCard(
                onOpenAppInfo = { openAppInfoSettings(context) }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderSectionCard(
    state: WallpaperState,
    isManualScanRunning: Boolean,
    onAddFolder: () -> Unit,
    onScanNow: () -> Unit,
    onSetAutoScan: (Int?) -> Unit,
    onRemoveFolder: (Uri) -> Unit
) {
    val context = LocalContext.current
    var showAutoScanSettings by rememberSaveable { mutableStateOf(false) }
    if (showAutoScanSettings && state.folders.isNotEmpty()) {
        AutoScanDialog(
            intervalMinutes = state.autoScanIntervalMinutes,
            onDismiss = { showAutoScanSettings = false },
            onSave = { minutes ->
                onSetAutoScan(minutes)
                showAutoScanSettings = false
            }
        )
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Wallpaper Folders",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                if (state.folders.isNotEmpty()) {
                    val folderWord = if (state.folders.size == 1) "folder" else "folders"
                    val imageWord = if (state.totalImageCount == 1) "image" else "images"
                    Text(
                        text = "${state.folders.size} $folderWord · ${state.totalImageCount} $imageWord",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            when (state.status) {
                WallpaperStatus.PERMISSION_LOST -> {
                    StatusErrorBanner(
                        message = "Folder access was lost. Please remove or re-add your wallpaper folder(s)."
                    )
                }
                WallpaperStatus.NO_USABLE_IMAGES -> {
                    val scopeLabel = if (state.folders.size == 1) {
                        "\"${state.folders.first().name}\""
                    } else {
                        "the selected folders"
                    }
                    val baseMsg = if (state.totalImageCount > 0) {
                        "Found ${state.totalImageCount} image(s) across $scopeLabel, but none could be decoded."
                    } else {
                        "No usable images were found in $scopeLabel."
                    }
                    val fullMsg = if (!state.statusDetail.isNullOrBlank()) {
                        "$baseMsg\nDetail: ${state.statusDetail}"
                    } else {
                        baseMsg
                    }
                    StatusErrorBanner(message = fullMsg)
                }
                WallpaperStatus.WALLPAPER_DISALLOWED -> {
                    StatusErrorBanner(
                        message = "Changing the wallpaper is disabled on this device or profile."
                    )
                }
                WallpaperStatus.OK -> {
                    if (state.folders.any { !it.hasPermission }) {
                        StatusErrorBanner(
                            message = "Some folders lost access and are skipped during rotation."
                        )
                    }
                }
            }

            if (state.folders.isEmpty()) {
                Text(
                    text = "No folders selected yet. Add one or more folders containing your wallpapers.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.folders.forEach { folder ->
                        FolderRowItem(
                            folder = folder,
                            onRemove = { onRemoveFolder(folder.uri) }
                        )
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAddFolder) {
                    Icon(
                        imageVector = Icons.Outlined.CreateNewFolder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (state.folders.isEmpty()) "Choose Folder" else "Add Folder")
                }
                if (state.folders.isNotEmpty()) {
                    OutlinedButton(onClick = onScanNow, enabled = !isManualScanRunning) {
                        if (isManualScanRunning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(if (isManualScanRunning) "Scanning…" else "Scan now")
                    }
                    OutlinedButton(onClick = { showAutoScanSettings = true }) {
                        val interval = state.autoScanIntervalMinutes?.toLong()
                        Text(if (interval == null) {
                            "Auto-scan off"
                        } else {
                            "Auto-scan ${WallpaperPlanner.formatIntervalLabel(interval)}"
                        })
                    }
                }
            }
            state.lastFolderScanMillis?.let { millis ->
                val scannedAt = DateUtils.formatDateTime(
                    context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME
                )
                Text(
                    text = "Last scan $scannedAt",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AutoScanDialog(
    intervalMinutes: Int?,
    onDismiss: () -> Unit,
    onSave: (Int?) -> Unit
) {
    val minimum = WallpaperPlanner.MIN_PERIODIC_INTERVAL_MINUTES
    var input by rememberSaveable(intervalMinutes) { mutableStateOf((intervalMinutes ?: 60).toString()) }
    val minutes = input.toIntOrNull()?.takeIf { it >= minimum }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Automatic folder scans") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Scan every (minutes)") },
                    supportingText = { Text("Minimum $minimum minutes. Android may delay scans.") },
                    isError = input.isNotEmpty() && minutes == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true
                )
                if (intervalMinutes != null) {
                    TextButton(onClick = { onSave(null) }) { Text("Turn off auto-scan") }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = minutes != null, onClick = { minutes?.let(onSave) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun FolderRowItem(
    folder: FolderEntry,
    onRemove: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = folder.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!folder.hasPermission) {
                    Text(
                        text = "Access lost — remove or re-add folder",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    val countLabel = if (folder.imageCount == 1) {
                        "1 image"
                    } else {
                        "${folder.imageCount} images"
                    }
                    Text(
                        text = countLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Remove ${folder.name}"
                )
            }
        }
    }
}

@Composable
private fun StatusErrorBanner(message: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleAndControlsCard(
    state: WallpaperState,
    presets: List<Long>,
    isConfigured: Boolean,
    isManualRunning: Boolean,
    onSelectInterval: (Long) -> Unit,
    onToggleShuffle: (Boolean) -> Unit,
    onSelectTarget: (WallpaperTarget) -> Unit,
    onChangeNow: () -> Unit,
    onTogglePause: () -> Unit
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Approximate rotation interval",
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { minutes ->
                        FilterChip(
                            enabled = isConfigured,
                            selected = state.intervalMinutes == minutes,
                            onClick = { onSelectInterval(minutes) },
                            label = { Text(WallpaperPlanner.formatIntervalLabel(minutes)) }
                        )
                    }
                }
                if (WallpaperPlanner.isShortInterval(state.intervalMinutes)) {
                    Text(
                        text = "~2 min test mode uses chained one-time work because Android limits periodic jobs to 15+ min. Battery saving or Doze may delay background runs when the screen is off.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "Shuffle order",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = if (state.isShuffle) {
                            "Pick a random wallpaper across selected folders"
                        } else {
                            "Cycle through images in folder alphabetical order"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.isShuffle,
                    enabled = isConfigured,
                    onCheckedChange = onToggleShuffle
                )
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Apply wallpaper to",
                    style = MaterialTheme.typography.titleSmall
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val targets = WallpaperTarget.entries
                    targets.forEachIndexed { index, target ->
                        SegmentedButton(
                            enabled = isConfigured,
                            selected = state.target == target,
                            onClick = { onSelectTarget(target) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = targets.size
                            )
                        ) {
                            Text(target.label)
                        }
                    }
                }
                if (state.target != WallpaperTarget.HOME) {
                    Text(
                        text = "On HyperOS 3, setting Lock Screen wallpaper here may affect Lock Screen depth or custom clock styles.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider()

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    enabled = isConfigured && !isManualRunning,
                    onClick = onChangeNow
                ) {
                    if (isManualRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Applying…")
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Change Now")
                    }
                }

                OutlinedButton(
                    enabled = isConfigured,
                    onClick = onTogglePause
                ) {
                    if (state.isPaused) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Resume")
                    } else {
                        Text("Pause")
                    }
                }
            }

            if (isConfigured) {
                val orderLabel = if (state.isShuffle) "Shuffle" else "Sequential"
                val intervalLabel = WallpaperPlanner.formatIntervalLabel(state.intervalMinutes)
                val statusText = if (state.isPaused) {
                    "Status: Paused · ${state.target.label} · $orderLabel"
                } else {
                    "Status: Active (every $intervalLabel) · ${state.target.label} · $orderLabel"
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun HyperOsSetupCard(onOpenAppInfo: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "HyperOS 3 Background Setup",
                    style = MaterialTheme.typography.titleSmall
                )
            }
            Text(
                text = "HyperOS aggressively throttles background jobs while the screen is off. Open App Info, enable Background autostart, and set Battery saver to No restrictions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FilledTonalButton(onClick = onOpenAppInfo) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open App Info")
            }
        }
    }
}

private fun openAppInfoSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}
