package com.videodownloader.app.data.storage

import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.coroutines.resume

/**
 * Implements §2.4 Saving Files pipeline:
 * 1. Stage to getExternalFilesDir("staging")/{downloadId}/ (or filesDir/staging/{downloadId}/)
 * 2. Publish with 1 MB buffer to MediaStore.Downloads (API 29+), public Downloads/VidGrab + MediaScanner (API 26-28),
 *    or SAF DocumentFile tree, auto-numbering duplicates and sanitizing names.
 * 3. Record content:// URI, displayName, mimeType, size.
 * 4. Clean up staging on finish/cancel/delete and orphaned staging / IS_PENDING=1 on startup.
 */
object StoragePublisher {

    private const val COPY_BUFFER_BYTES = 1024 * 1024 // 1 MB buffer (§2.4)
    private const val RELATIVE_VIDGRAB = "Download/VidGrab"

    data class PublishedFile(
        val contentUri: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
    )

    sealed class DeleteResult {
        object Deleted : DeleteResult()
        data class NeedsUserPermission(val intentSender: IntentSender) : DeleteResult()
        data class Failed(val message: String) : DeleteResult()
    }

    /** Staging root directory — never cacheDir (§2.4). */
    fun getStagingRoot(context: Context): File {
        val base = context.getExternalFilesDir("staging") ?: File(context.filesDir, "staging")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun getStagingDir(context: Context, downloadId: String): File {
        val dir = File(getStagingRoot(context), downloadId)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun deleteStagingDir(context: Context, downloadId: String) {
        runCatching {
            val dir = File(getStagingRoot(context), downloadId)
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    /** Returns an existing verified staged media file (for resuming an interrupted Saving step). */
    fun findStagedMediaFile(context: Context, downloadId: String): File? {
        val dir = File(getStagingRoot(context), downloadId)
        if (!dir.exists() || !dir.isDirectory) return null
        val mediaExts = setOf("mp4", "mkv", "webm", "m4v", "mov", "flv", "3gp", "ts", "m4a", "mp3", "aac", "ogg", "opus", "wav", "flac")
        return dir.listFiles()
            ?.filter { it.isFile && it.length() > 0 && it.extension.lowercase() in mediaExts && !it.name.endsWith(".part") }
            ?.maxByOrNull { it.length() }
    }

    /**
     * Checks whether the device has at least 2 × estimatedBytes available on staging storage
     * (and public storage when saving to Downloads) (§2.4).
     */
    fun hasEnoughSpace(context: Context, estimatedBytes: Long?): Boolean {
        if (estimatedBytes == null || estimatedBytes <= 0L) return true
        val required = estimatedBytes * 2L
        return runCatching {
            val stagingRoot = getStagingRoot(context)
            val stat = StatFs(stagingRoot.absolutePath)
            stat.availableBytes >= required
        }.getOrDefault(true)
    }

    fun formatRequiredSpace(estimatedBytes: Long): String {
        val required = estimatedBytes * 2L
        return when {
            required >= 1024L * 1024L * 1024L -> "%.2f GB".format(java.util.Locale.US, required / (1024.0 * 1024.0 * 1024.0))
            required >= 1024L * 1024L -> "%.1f MB".format(java.util.Locale.US, required / (1024.0 * 1024.0))
            else -> "%.1f KB".format(java.util.Locale.US, required / 1024.0)
        }
    }

    /**
     * §2.4: Sanitize display name — replace `/ \ : * ? " < > |` and control chars with `_`,
     * drop leading dots, cut to 120 chars keeping extension.
     */
    fun sanitizeFileName(rawTitle: String?, extension: String): String {
        val ext = extension.trim().trimStart('.').lowercase().ifBlank { "mp4" }
        val filtered = buildString {
            (rawTitle ?: "video").forEach { ch ->
                val isIllegal = ch in "/\\:*?\"<>|" || ch.code < 0x20 || ch.code == 0x7F
                append(if (isIllegal) '_' else ch)
            }
        }
        val rawBase = filtered
            .replace(Regex("[\\u200B-\\u200F\\uFEFF]"), "")
            .trim()
            .trimStart('.')
            .trim()

        val strippedBase = if (rawBase.endsWith(".$ext", ignoreCase = true)) {
            rawBase.dropLast(ext.length + 1)
        } else {
            rawBase
        }.trim().trimStart('.').trimEnd('.', ' ').ifBlank { "video" }

        val maxBaseLen = (120 - ext.length - 1).coerceAtLeast(1)
        var clippedBase = strippedBase.take(maxBaseLen)
        if (clippedBase.isNotEmpty() && Character.isHighSurrogate(clippedBase.last())) {
            clippedBase = clippedBase.dropLast(1)
        }
        clippedBase = clippedBase.trimEnd('.', ' ').ifBlank { "video" }
        return "$clippedBase.$ext"
    }

    fun mimeTypeForExtension(ext: String, isAudioOnly: Boolean = false): String = when (ext.lowercase().trimStart('.')) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> if (isAudioOnly) "audio/webm" else "video/webm"
        "mov" -> "video/quicktime"
        "flv" -> "video/x-flv"
        "3gp" -> "video/3gpp"
        "ts" -> "video/mp2t"
        "m4a", "aac" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "opus" -> "audio/opus"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        "srt" -> "application/x-subrip"
        "vtt" -> "text/vtt"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> if (isAudioOnly) "audio/*" else "video/*"
    }

    /** Validates whether a picked SAF tree URI still has persistable R/W grant and exists. */
    fun isPickedFolderAvailable(context: Context, treeUriString: String?): Boolean {
        if (treeUriString.isNullOrBlank()) return false
        val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return false
        if (!DocumentsContract.isTreeUri(treeUri)) return false
        val hasGrant = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }
        if (!hasGrant) return false
        val doc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull() ?: return false
        return runCatching { doc.exists() && doc.isDirectory && doc.canWrite() }.getOrDefault(false)
    }

    /** Human-readable folder name for Settings display (§2.4, Design §9). */
    fun getFolderDisplayName(context: Context, treeUriString: String?): String {
        if (treeUriString.isNullOrBlank()) return "Downloads"
        return runCatching {
            val uri = Uri.parse(treeUriString)
            val doc = DocumentFile.fromTreeUri(context, uri)
            doc?.name?.takeIf { it.isNotBlank() }
                ?: uri.path?.substringAfterLast(':')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "Custom folder"
        }.getOrDefault("Custom folder")
    }

    /**
     * Publishes staged media file (plus optional sidecar subtitles & thumbnail) to either the
     * picked SAF folder or Downloads/VidGrab, returning the published media file record.
     *
     * Calls [onSaveProgress] with 0..100 for `Saving... {n}%`.
     */
    suspend fun publishDownload(
        context: Context,
        stagedMediaFile: File,
        sidecars: List<Pair<File, String>>, // Pair(stagedFile, extensionWithPrefix e.g. "en.srt" or "jpg")
        preferredTitle: String?,
        isAudioOnly: Boolean,
        customTreeUri: String?,
        onSaveProgress: (Int) -> Unit,
        onPickedFolderUnavailable: suspend () -> Unit,
    ): PublishedFile = withContext(Dispatchers.IO) {
        if (!stagedMediaFile.exists() || stagedMediaFile.length() <= 0L) {
            throw IOException("Staged file missing or empty")
        }

        val ext = stagedMediaFile.extension.ifBlank { if (isAudioOnly) "m4a" else "mp4" }
        val sanitizedName = sanitizeFileName(preferredTitle, ext)
        val mime = mimeTypeForExtension(ext, isAudioOnly)

        val useSaf = if (!customTreeUri.isNullOrBlank()) {
            if (isPickedFolderAvailable(context, customTreeUri)) {
                true
            } else {
                onPickedFolderUnavailable()
                false
            }
        } else {
            false
        }

        val totalBytes = stagedMediaFile.length() + sidecars.sumOf { it.first.length() }
        var copiedBytesTotal = 0L

        fun reportProgress(delta: Long) {
            copiedBytesTotal += delta
            if (totalBytes > 0) {
                val pct = ((copiedBytesTotal * 100L) / totalBytes).toInt().coerceIn(0, 100)
                onSaveProgress(pct)
            }
        }

        onSaveProgress(0)

        val publishedMedia = if (useSaf && customTreeUri != null) {
            val treeUri = Uri.parse(customTreeUri)
            val treeDoc = DocumentFile.fromTreeUri(context, treeUri)
                ?: throw IOException("Picked folder unavailable")
            val uniqueName = pickUniqueSafName(treeDoc, sanitizedName)
            val baseName = uniqueName.substringBeforeLast('.')

            val mainDoc = createSafDocument(context, treeDoc, mime, uniqueName)
                ?: throw IOException("Couldn't create output file in picked folder")

            try {
                copyFileToUri(context.contentResolver, stagedMediaFile, mainDoc.uri) { reportProgress(it) }
            } catch (e: Exception) {
                runCatching { mainDoc.delete() }
                throw mapStorageException(e)
            }

            // Publish sidecars using the exact same baseName
            sidecars.forEach { (sidecarFile, suffix) ->
                if (sidecarFile.exists() && sidecarFile.length() > 0L) {
                    val sidecarName = "$baseName.$suffix"
                    val sidecarMime = mimeTypeForExtension(suffix.substringAfterLast('.'))
                    treeDoc.createFile(sidecarMime, sidecarName)?.let { doc ->
                        runCatching {
                            copyFileToUri(context.contentResolver, sidecarFile, doc.uri) { reportProgress(it) }
                        }
                    }
                }
            }

            PublishedFile(
                contentUri = mainDoc.uri.toString(),
                displayName = uniqueName,
                mimeType = mime,
                sizeBytes = stagedMediaFile.length(),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishToMediaStoreQ(
                context = context,
                stagedMediaFile = stagedMediaFile,
                sidecars = sidecars,
                sanitizedName = sanitizedName,
                mime = mime,
                onChunk = ::reportProgress,
            )
        } else {
            publishToLegacyDownloads(
                context = context,
                stagedMediaFile = stagedMediaFile,
                sidecars = sidecars,
                sanitizedName = sanitizedName,
                mime = mime,
                onChunk = ::reportProgress,
            )
        }

        onSaveProgress(100)
        publishedMedia
    }

    private fun publishToMediaStoreQ(
        context: Context,
        stagedMediaFile: File,
        sidecars: List<Pair<File, String>>,
        sanitizedName: String,
        mime: String,
        onChunk: (Long) -> Unit,
    ): PublishedFile {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existingNames = queryExistingMediaStoreNames(resolver, collection)
        val uniqueName = pickUniqueName(sanitizedName, existingNames)
        val baseName = uniqueName.substringBeforeLast('.')

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_VIDGRAB)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("Failed to create MediaStore entry")

        try {
            copyFileToUri(resolver, stagedMediaFile, uri, onChunk)
            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw mapStorageException(e)
        }

        // Publish sidecars (subtitles, thumbnail) with matching base name
        sidecars.forEach { (sidecarFile, suffix) ->
            if (sidecarFile.exists() && sidecarFile.length() > 0L) {
                val sidecarName = "$baseName.$suffix"
                val sidecarMime = mimeTypeForExtension(suffix.substringAfterLast('.'))
                val scValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sidecarName)
                    put(MediaStore.MediaColumns.MIME_TYPE, sidecarMime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_VIDGRAB)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val scUri = runCatching { resolver.insert(collection, scValues) }.getOrNull()
                if (scUri != null) {
                    runCatching {
                        copyFileToUri(resolver, sidecarFile, scUri, onChunk)
                        resolver.update(scUri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    }.onFailure {
                        runCatching { resolver.delete(scUri, null, null) }
                    }
                }
            }
        }

        return PublishedFile(
            contentUri = uri.toString(),
            displayName = uniqueName,
            mimeType = mime,
            sizeBytes = stagedMediaFile.length(),
        )
    }

    @Suppress("DEPRECATION")
    private suspend fun publishToLegacyDownloads(
        context: Context,
        stagedMediaFile: File,
        sidecars: List<Pair<File, String>>,
        sanitizedName: String,
        mime: String,
        onChunk: (Long) -> Unit,
    ): PublishedFile {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val vidGrabDir = File(downloadsDir, "VidGrab").apply { mkdirs() }
        val existingNames = vidGrabDir.list()?.toSet() ?: emptySet()
        val uniqueName = pickUniqueName(sanitizedName, existingNames)
        val baseName = uniqueName.substringBeforeLast('.')
        val destFile = File(vidGrabDir, uniqueName)

        try {
            copyFileToFile(stagedMediaFile, destFile, onChunk)
        } catch (e: Exception) {
            runCatching { destFile.delete() }
            throw mapStorageException(e)
        }

        val scanPaths = mutableListOf(destFile.absolutePath)
        val scanMimes = mutableListOf(mime)

        sidecars.forEach { (sidecarFile, suffix) ->
            if (sidecarFile.exists() && sidecarFile.length() > 0L) {
                val scDest = File(vidGrabDir, "$baseName.$suffix")
                runCatching {
                    copyFileToFile(sidecarFile, scDest, onChunk)
                    scanPaths += scDest.absolutePath
                    scanMimes += mimeTypeForExtension(suffix.substringAfterLast('.'))
                }
            }
        }

        val scannedUri = scanFileBlocking(context, destFile.absolutePath, mime)
        if (scanPaths.size > 1) {
            MediaScannerConnection.scanFile(context, scanPaths.drop(1).toTypedArray(), scanMimes.drop(1).toTypedArray(), null)
        }

        return PublishedFile(
            contentUri = scannedUri?.toString() ?: Uri.fromFile(destFile).toString(),
            displayName = uniqueName,
            mimeType = mime,
            sizeBytes = stagedMediaFile.length(),
        )
    }

    private suspend fun scanFileBlocking(context: Context, path: String, mime: String): Uri? =
        suspendCancellableCoroutine { cont ->
            MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime)) { _, uri ->
                if (cont.isActive) cont.resume(uri)
            }
        }

    private fun copyFileToUri(
        resolver: ContentResolver,
        source: File,
        destUri: Uri,
        onChunk: (Long) -> Unit,
    ) {
        val out = resolver.openOutputStream(destUri)
            ?: throw IOException("Unable to open destination stream")
        out.use { output ->
            FileInputStream(source).use { input ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                    onChunk(read.toLong())
                }
                output.flush()
            }
        }
    }

    private fun copyFileToFile(source: File, dest: File, onChunk: (Long) -> Unit) {
        dest.outputStream().use { output ->
            FileInputStream(source).use { input ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                    onChunk(read.toLong())
                }
                output.flush()
            }
        }
    }

    private fun mapStorageException(e: Exception): IOException {
        val msg = e.message.orEmpty()
        if (msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true) ||
            msg.contains("not enough space", ignoreCase = true)
        ) {
            return IOException("Not enough storage space", e)
        }
        return if (e is IOException) e else IOException(msg.ifBlank { "Failed to save file" }, e)
    }

    private fun queryExistingMediaStoreNames(resolver: ContentResolver, collection: Uri): Set<String> {
        val names = mutableSetOf<String>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return names
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$RELATIVE_VIDGRAB%")
        runCatching {
            resolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(idx)?.let { names.add(it) }
                    }
                }
            }
        }
        return names
    }

    private fun createSafDocument(
        context: Context,
        treeDoc: DocumentFile,
        mime: String,
        uniqueName: String,
    ): DocumentFile? {
        val ext = uniqueName.substringAfterLast('.', "").lowercase()
        val base = if (ext.isNotEmpty()) uniqueName.substringBeforeLast('.') else uniqueName
        val mappedExt = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)

        val candidates = buildList {
            add(mime to uniqueName)
            if (mime != "application/octet-stream") {
                add("application/octet-stream" to uniqueName)
            }
            if (ext.isNotEmpty() && mappedExt?.equals(ext, ignoreCase = true) == true) {
                add(mime to base)
            }
            add("*/*" to uniqueName)
            val asciiSafe = uniqueName.replace(Regex("[^a-zA-Z0-9._ ()-]"), "_").ifBlank { "download.$ext" }
            if (asciiSafe != uniqueName) {
                add("application/octet-stream" to asciiSafe)
            }
        }.distinct()

        for ((candidateMime, candidateName) in candidates) {
            val doc = runCatching { treeDoc.createFile(candidateMime, candidateName) }.getOrNull()
                ?: runCatching {
                    val createdUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        treeDoc.uri,
                        candidateMime,
                        candidateName,
                    )
                    createdUri?.let { DocumentFile.fromSingleUri(context, it) }
                }.getOrNull()

            if (doc != null) {
                val createdName = doc.name
                if (ext.isNotEmpty() && createdName != null && !createdName.endsWith(".$ext", ignoreCase = true)) {
                    runCatching { doc.renameTo(uniqueName) }
                }
                return doc
            }
        }
        return null
    }

    private fun pickUniqueSafName(dir: DocumentFile, desiredName: String): String {
        val existing = runCatching { dir.listFiles().mapNotNull { it.name }.toSet() }.getOrDefault(emptySet())
        return pickUniqueName(desiredName, existing)
    }

    /** §2.4: Number names before inserting: `Title (1).mp4`, `Title (2).mp4`. Never overwrite. */
    fun pickUniqueName(desiredName: String, existingNames: Set<String>): String {
        if (existingNames.none { it.equals(desiredName, ignoreCase = true) }) {
            return desiredName
        }
        val dotIdx = desiredName.lastIndexOf('.')
        val base = if (dotIdx > 0) desiredName.substring(0, dotIdx) else desiredName
        val ext = if (dotIdx > 0) desiredName.substring(dotIdx) else ""
        var counter = 1
        while (counter < 10_000) {
            val candidate = "$base ($counter)$ext"
            if (existingNames.none { it.equals(candidate, ignoreCase = true) }) {
                return candidate
            }
            counter++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    /**
     * Deletes a published destination `content://` URI (§2.4).
     * Handles `SecurityException` on Android 10 (`RecoverableSecurityException`) and Android 11+ (`MediaStore.createDeleteRequest`).
     */
    suspend fun deletePublishedUri(context: Context, uriString: String?): DeleteResult = withContext(Dispatchers.IO) {
        if (uriString.isNullOrBlank()) return@withContext DeleteResult.Deleted
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return@withContext DeleteResult.Deleted

        if (uri.scheme == "file") {
            runCatching { uri.path?.let { File(it).delete() } }
            return@withContext DeleteResult.Deleted
        }

        // SAF document URI
        if (uriString.contains("/tree/")) {
            val doc = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (doc == null || !doc.exists()) return@withContext DeleteResult.Deleted
            return@withContext if (runCatching { doc.delete() }.getOrDefault(false)) {
                DeleteResult.Deleted
            } else {
                DeleteResult.Failed("Could not delete file")
            }
        }

        val resolver = context.contentResolver
        try {
            resolver.delete(uri, null, null)
            DeleteResult.Deleted
        } catch (sec: SecurityException) {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val pi: PendingIntent = MediaStore.createDeleteRequest(resolver, listOf(uri))
                    DeleteResult.NeedsUserPermission(pi.intentSender)
                }
                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && sec is RecoverableSecurityException -> {
                    DeleteResult.NeedsUserPermission(sec.userAction.actionIntent.intentSender)
                }
                else -> DeleteResult.Failed("Permission denied deleting file")
            }
        } catch (_: Exception) {
            // File already gone -> remove record without a message (§2.4)
            DeleteResult.Deleted
        }
    }

    /** Builds an ACTION_VIEW intent using only the stored content:// URI and MIME type (§2.4). */
    fun buildOpenIntent(uriString: String, mimeType: String?): Intent {
        val uri = Uri.parse(uriString)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Builds an ACTION_SEND intent using EXTRA_STREAM = stored content:// URI (§2.4). */
    fun buildShareIntent(uriString: String, mimeType: String?, title: String?): Intent {
        val uri = Uri.parse(uriString)
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType ?: "*/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (!title.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Startup cleanup (§2.4 step 5):
     * Delete staging folders that belong to no download, and app's own MediaStore entries with
     * IS_PENDING = 1 that no active download owns.
     */
    suspend fun cleanupOrphansOnStartup(
        context: Context,
        knownDownloadIds: Set<String>,
        activeDownloadIds: Set<String>,
    ) = withContext(Dispatchers.IO) {
        // 1. Orphaned staging folders
        runCatching {
            val root = getStagingRoot(context)
            root.listFiles()?.forEach { dir ->
                if (dir.isDirectory && dir.name !in knownDownloadIds) {
                    dir.deleteRecursively()
                }
            }
        }

        // 2. Orphaned MediaStore IS_PENDING = 1 entries owned by this app
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activeDownloadIds.isEmpty()) {
            runCatching {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                val selection = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
                val args = arrayOf(context.packageName)
                resolver.query(collection, projection, selection, args, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val itemUri = ContentUris.withAppendedId(collection, id)
                        runCatching { resolver.delete(itemUri, null, null) }
                    }
                }
            }
        }
    }
}
