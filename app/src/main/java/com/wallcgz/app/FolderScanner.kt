package com.wallcgz.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ScannedImage(
    val uri: Uri,
    val name: String
)

sealed interface FolderScanResult {
    data object PermissionLost : FolderScanResult
    data class Success(
        val folderName: String,
        val images: List<ScannedImage>
    ) : FolderScanResult
}

data class ConfiguredFolderScan(
    val configVersion: Long,
    val outcome: MultiFolderOutcome,
    val imagePools: List<List<ScannedImage>>
)

object FolderScanner {
    private const val TAG = "FolderScanner"
    private const val MAX_DEPTH = 4
    private const val MAX_IMAGES = 2000
    private val scanMutex = Mutex()

    private val CHILD_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )

    suspend fun scanConfiguredFolders(context: Context): ConfiguredFolderScan? =
        withContext(Dispatchers.IO) {
            scanMutex.withLock {
                val state = WallpaperPrefs.stateMutex.withLock { WallpaperPrefs.readState(context) }
                if (state.folders.isEmpty()) return@withLock null

                val updatedFolders = ArrayList<FolderEntry>(state.folders.size)
                val imagePools = ArrayList<List<ScannedImage>>(state.folders.size)
                for (folder in state.folders) {
                    ensureActive()
                    when (val result = scan(context, folder.uri)) {
                        FolderScanResult.PermissionLost -> {
                            updatedFolders.add(folder.copy(imageCount = 0, hasPermission = false))
                        }
                        is FolderScanResult.Success -> {
                            updatedFolders.add(folder.copy(
                                name = result.folderName,
                                imageCount = result.images.size,
                                hasPermission = true
                            ))
                            imagePools.add(result.images)
                        }
                    }
                }

                ensureActive()
                val outcome = WallpaperPlanner.evaluateMultiFolderScan(
                    updatedFolders.map { MultiFolderScanInput(it.hasPermission, it.imageCount) }
                )
                val saved = WallpaperPrefs.updateFoldersSnapshot(
                    context, state.configVersion, updatedFolders, outcome
                )
                if (saved) ConfiguredFolderScan(state.configVersion, outcome, imagePools) else null
            }
        }

    fun scan(context: Context, folderUri: Uri): FolderScanResult {
        val folder = DocumentFile.fromTreeUri(context, folderUri)
        if (folder == null || !folder.exists() || !folder.canRead()) {
            return FolderScanResult.PermissionLost
        }

        val folderName = folder.name?.takeIf { it.isNotBlank() }
            ?: folderUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
            ?: "Selected folder"

        val images = try {
            scanViaDocumentsContract(context, folderUri)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission lost while scanning $folderUri", e)
            return FolderScanResult.PermissionLost
        } catch (e: RuntimeException) {
            Log.w(TAG, "DocumentsContract scan failed, falling back to DocumentFile", e)
            scanViaDocumentFile(folder)
        }

        val sorted = images.sortedBy { it.name.lowercase() }
        return FolderScanResult.Success(
            folderName = folderName,
            images = sorted
        )
    }

    private fun scanViaDocumentsContract(context: Context, treeUri: Uri): List<ScannedImage> {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val queue = ArrayDeque<Pair<String, Int>>()
        val visitedDirs = HashSet<String>()
        val results = ArrayList<ScannedImage>()

        queue.add(rootDocId to 0)
        visitedDirs.add(rootDocId)

        while (queue.isNotEmpty() && results.size < MAX_IMAGES) {
            val (dirDocId, depth) = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)

            context.contentResolver.query(
                childrenUri,
                CHILD_PROJECTION,
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

                if (idCol < 0) return@use

                while (cursor.moveToNext() && results.size < MAX_IMAGES) {
                    val docId = cursor.getString(idCol) ?: continue
                    val displayName = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val mimeType = if (mimeCol >= 0) cursor.getString(mimeCol) else null

                    if (mimeType.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)) {
                        val isHidden = displayName?.startsWith(".") == true
                        if (!isHidden && depth < MAX_DEPTH && visitedDirs.add(docId)) {
                            queue.add(docId to depth + 1)
                        }
                    } else if (WallpaperPlanner.isUsableImageDocument(mimeType, displayName)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        results.add(
                            ScannedImage(
                                uri = docUri,
                                name = displayName ?: docId
                            )
                        )
                    }
                }
            }
        }

        return results
    }

    private fun scanViaDocumentFile(root: DocumentFile): List<ScannedImage> {
        val results = ArrayList<ScannedImage>()
        val queue = ArrayDeque<Pair<DocumentFile, Int>>()
        queue.add(root to 0)

        while (queue.isNotEmpty() && results.size < MAX_IMAGES) {
            val (dir, depth) = queue.removeFirst()
            for (child in dir.listFiles()) {
                if (results.size >= MAX_IMAGES) break
                val name = child.name
                if (child.isDirectory) {
                    if (name?.startsWith(".") != true && depth < MAX_DEPTH) {
                        queue.add(child to depth + 1)
                    }
                } else if (WallpaperPlanner.isUsableImageDocument(child.type, name)) {
                    results.add(
                        ScannedImage(
                            uri = child.uri,
                            name = name ?: child.uri.lastPathSegment.orEmpty()
                        )
                    )
                }
            }
        }

        return results
    }
}
