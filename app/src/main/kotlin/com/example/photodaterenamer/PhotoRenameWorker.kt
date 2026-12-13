package com.example.photodaterenamer

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeSet
import java.util.regex.Pattern

class PhotoRenameWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val PREFS_NAME = "AddDateToPhotosPrefs"
        const val DATE_FORMAT_KEY = "date_format"
        const val TREE_URI_KEY = "tree_uri"
        const val DEFAULT_DATE_FORMAT = "yyyyMMdd_HHmmss"
        private const val TAG = "PhotoRenameWorker"
    }

    private var lastError: String = ""

    private val prefs: SharedPreferences by lazy {
        applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val datePattern: String by lazy {
        prefs.getString(DATE_FORMAT_KEY, DEFAULT_DATE_FORMAT) ?: DEFAULT_DATE_FORMAT
    }

    private val dateFormat: SimpleDateFormat by lazy {
        SimpleDateFormat(datePattern, Locale.US)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            delay(inputData.getInt("DELAY_SECONDS", 8) * 1000L)
            lastError = ""

            val treeStr = prefs.getString(TREE_URI_KEY, null)
            val codes: List<Int>
            // SAF access is sufficient for renaming; media permission is only
            // required for the MediaStore fallback path.
            val permGranted: Boolean

            if (treeStr != null) {
                val treeUri = Uri.parse(treeStr)
                if (!hasTreePermission(treeUri)) {
                    return@withContext Result.failure(
                        Data.Builder()
                            .putString("error", "Доступ к папке отозван. Выбери папку заново.")
                            .build()
                    )
                }
                permGranted = true
                codes = renameViaSaf(treeUri)
            } else {
                permGranted = hasMediaPermission()
                codes = queryRecentMediaFiles().map { renameWithExifDate(it) }
            }

            var renamed = 0
            var skipped = 0
            var noExif = 0
            var failed = 0
            for (code in codes) {
                when (code) {
                    0 -> renamed++
                    1 -> skipped++
                    2 -> noExif++
                    else -> failed++
                }
            }

            Log.i(TAG, "Found ${codes.size}, renamed $renamed, skipped $skipped, noExif $noExif, failed $failed, perm=$permGranted, tree=$treeStr, lastError=$lastError")

            val outputData = Data.Builder()
                .putInt("renamed_count", renamed)
                .putInt("found_count", codes.size)
                .putInt("skipped_count", skipped)
                .putInt("no_exif_count", noExif)
                .putInt("failed_count", failed)
                .putBoolean("perm_granted", permGranted)
                .putString("last_error", lastError)
                .build()

            Result.success(outputData)
        } catch (e: Exception) {
            Log.e(TAG, "Work failed", e)
            Result.failure(
                Data.Builder()
                    .putString("error", e.message ?: e.toString())
                    .build()
            )
        }
    }

    private fun hasTreePermission(treeUri: Uri): Boolean =
        applicationContext.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }

    private fun hasMediaPermission(): Boolean {
        fun granted(p: String) = ContextCompat.checkSelfPermission(
            applicationContext, p
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                granted(android.Manifest.permission.READ_MEDIA_IMAGES) ||
                    granted(android.Manifest.permission.READ_MEDIA_VIDEO) ||
                    granted(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                granted(android.Manifest.permission.READ_MEDIA_IMAGES) ||
                    granted(android.Manifest.permission.READ_MEDIA_VIDEO)
            else -> granted(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    // ---------------------------------------------------------------------
    // SAF path (primary): user-picked folder tree with write access
    // ---------------------------------------------------------------------

    private fun renameViaSaf(treeUri: Uri): List<Int> {
        // Case-insensitive: DCIM usually lives on FAT/exFAT
        val existingNames = TreeSet(String.CASE_INSENSITIVE_ORDER)
        val docs = listTreeMedia(treeUri, existingNames)
        return docs.map { (uri, name, mime) -> renameOneDoc(uri, name, mime, existingNames) }
    }

    /**
     * Lists DSC* media files inside the picked folder tree and collects all
     * existing display names for collision-safe renaming.
     */
    private fun listTreeMedia(
        treeUri: Uri,
        existingNames: MutableSet<String>
    ): List<Triple<Uri, String, String>> {
        val out = mutableListOf<Triple<Uri, String, String>>()
        val resolver = applicationContext.contentResolver
        try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
            val proj = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            resolver.query(childrenUri, proj, null, null, null)?.use { c ->
                val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val docId = c.getString(idCol) ?: continue
                    val name = c.getString(nameCol) ?: continue
                    val mime = c.getString(mimeCol) ?: ""
                    existingNames.add(name)
                    if (name.uppercase(Locale.US).startsWith("DSC") &&
                        (mime.startsWith("image/") || mime.startsWith("video/"))
                    ) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(Triple(docUri, name, mime))
                    }
                }
            }
        } catch (e: Exception) {
            lastError = "Не удалось прочитать папку: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, "Tree query failed", e)
        }
        return out
    }

    /**
     * Renames one document via SAF. Returns: 0 = renamed, 1 = skipped,
     * 2 = no date, 3 = failed. Appends _001, _002… on name collision.
     */
    private fun renameOneDoc(
        docUri: Uri,
        name: String,
        mimeType: String,
        existingNames: MutableSet<String>
    ): Int {
        if (alreadyHasDateInName(name)) return 1
        try {
            val date = readCaptureDate(docUri, mimeType) ?: return 2
            val newName = buildUniqueName(date, name, existingNames)
            DocumentsContract.renameDocument(applicationContext.contentResolver, docUri, newName)
            existingNames.remove(name)
            existingNames.add(newName)
            Log.i(TAG, "Renamed $name -> $newName")
            return 0
        } catch (e: Exception) {
            lastError = "$name: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, "Failed to rename $name", e)
            return 3
        }
    }

    // ---------------------------------------------------------------------
    // MediaStore fallback (read-only access; rename may be rejected by OS)
    // ---------------------------------------------------------------------

    private fun queryRecentMediaFiles(): List<MediaFile> {
        val files = mutableListOf<MediaFile>()
        val resolver: ContentResolver = applicationContext.contentResolver

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )

        val selection = "(${MediaStore.MediaColumns.MIME_TYPE} LIKE ? OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE ?) AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf(
            "image/%",
            "video/%",
            "DSC%",   // Sony camera files (case-insensitive in SQLite)
            "%DCIM%"  // any DCIM folder (Camera, 100ANDRO, etc.)
        )

        val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        resolver.query(
            uri, projection, selection, selectionArgs,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: ""
                val mimeType = cursor.getString(2) ?: ""
                val relativePath = cursor.getString(3) ?: ""
                if (name.uppercase(Locale.US).startsWith("DSC")) {
                    files.add(MediaFile(id, name, mimeType, relativePath))
                }
            }
        }
        return files
    }

    /** Same return codes as renameOneDoc. */
    private fun renameWithExifDate(file: MediaFile): Int {
        if (alreadyHasDateInName(file.name)) return 1
        val resolver: ContentResolver = applicationContext.contentResolver
        try {
            val uri = Uri.withAppendedPath(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                file.id.toString()
            )
            val date = readCaptureDate(uri, file.mimeType) ?: return 2
            val newName = "${dateFormat.format(date)}_${removeExtension(file.name)}" +
                extSuffix(file.name)

            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
            }
            val rows = resolver.update(uri, contentValues, null, null)
            if (rows > 0) {
                Log.i(TAG, "Renamed ${file.name} -> $newName")
                return 0
            }
            lastError = "MediaStore отклонил переименование ${file.name}"
            return 3
        } catch (e: Exception) {
            lastError = "${file.name}: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, "Failed to rename ${file.name}", e)
            return 3
        }
    }

    // ---------------------------------------------------------------------
    // Capture date extraction
    // ---------------------------------------------------------------------

    /** Reads the capture date: EXIF for images, container metadata for video. */
    private fun readCaptureDate(uri: Uri, mimeType: String): Date? {
        val resolver = applicationContext.contentResolver
        if (mimeType.startsWith("image/")) {
            try {
                resolver.openInputStream(uri)?.use { input ->
                    val exif = ExifInterface(input)
                    val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                        ?: exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)
                    parseExifDate(raw)?.let { return it }
                }
            } catch (e: Exception) {
                Log.w(TAG, "EXIF read failed for $uri: ${e.message}")
            }
        }
        if (mimeType.startsWith("video/")) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(applicationContext, uri)
                val raw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                parseVideoDate(raw)?.let { return it }
            } catch (e: Exception) {
                Log.w(TAG, "Video metadata read failed for $uri: ${e.message}")
            } finally {
                try { mmr.release() } catch (_: Exception) { }
            }
        }
        return null
    }

    /** EXIF: "yyyy:MM:dd HH:mm:ss" */
    private fun parseExifDate(raw: String?): Date? {
        if (raw.isNullOrBlank()) return null
        return try {
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply {
                isLenient = false
            }.parse(raw.trim())
        } catch (_: Exception) {
            null
        }
    }

    /** MP4/MOV: "yyyyMMdd'T'HHmmss.SSS'Z'" (UTC) or "yyyy-MM-dd HH:mm:ss". */
    private fun parseVideoDate(raw: String?): Date? {
        if (raw.isNullOrBlank()) return null
        val formats = listOf(
            "yyyyMMdd'T'HHmmss.SSS'Z'",
            "yyyyMMdd'T'HHmmss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in formats) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    if (pattern.endsWith("'Z'")) timeZone = TimeZone.getTimeZone("UTC")
                }
                return sdf.parse(raw.trim())
            } catch (_: Exception) { }
        }
        Log.w(TAG, "Unrecognized video date: $raw")
        return null
    }

    // ---------------------------------------------------------------------
    // Naming helpers
    // ---------------------------------------------------------------------

    /** DATE_original.ext, with _001/_002… suffix until the name is free. */
    private fun buildUniqueName(date: Date, originalName: String, existingNames: Set<String>): String {
        val stem = "${dateFormat.format(date)}_${removeExtension(originalName)}"
        val suffix = extSuffix(originalName)
        var candidate = "$stem$suffix"
        var counter = 1
        while (existingNames.contains(candidate) && counter < 1000) {
            candidate = "${stem}_${counter.toString().padStart(3, '0')}$suffix"
            counter++
        }
        return candidate
    }

    private fun extSuffix(filename: String): String {
        val dot = filename.lastIndexOf('.')
        return if (dot >= 0) "." + filename.substring(dot + 1).lowercase(Locale.US) else ""
    }

    private fun removeExtension(filename: String): String {
        val dot = filename.lastIndexOf('.')
        return if (dot >= 0) filename.substring(0, dot) else filename
    }

    /**
     * True if the filename already contains a date in any supported format.
     * Prevents double-appending dates when the user changes the format.
     */
    private fun alreadyHasDateInName(filename: String): Boolean {
        val nameWithoutExt = removeExtension(filename)
        val datePatterns = listOf(
            // Compact: yyyyMMdd_HHmmss / yyyyMMdd-HHmmss / yyyyMMdd.HHmmss
            Pattern.compile("^\\d{8}[-_.]\\d{6}"),
            // Compact date followed by a separator: yyyyMMdd_DSC…
            Pattern.compile("^\\d{8}[-_.]"),
            // Full date with separators (year first): yyyy-MM-dd etc.
            Pattern.compile("\\d{4}[-_.]\\d{2}[-_.]\\d{2}"),
            // Full date with separators (day/month first): dd-MM-yyyy etc.
            Pattern.compile("\\d{2}[-_.]\\d{2}[-_.]\\d{4}")
        )
        return datePatterns.any { it.matcher(nameWithoutExt).find() }
    }

    data class MediaFile(
        val id: Long,
        val name: String,
        val mimeType: String,
        val relativePath: String
    )
}