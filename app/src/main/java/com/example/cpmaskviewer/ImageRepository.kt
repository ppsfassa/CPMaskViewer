package com.example.cpmaskviewer

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException

data class ImageEntry(
    val uri: Uri,
    val name: String,
    val mimeType: String? = null
)

sealed interface SaveResult {
    data class Saved(val fileName: String, val overwritten: Boolean) : SaveResult
    data class AlreadyExists(val existingUri: Uri, val fileName: String) : SaveResult
    data class Error(val message: String) : SaveResult
}

object NaturalSort {
    /**
     * Compares two strings naturally so numeric segments sort by value (e.g. "img2.png" < "img10.png").
     */
    fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val lenA = a.length
        val lenB = b.length

        while (ia < lenA && ib < lenB) {
            val ca = a[ia]
            val cb = b[ib]

            if (ca.isDigit() && cb.isDigit()) {
                val startA = ia
                while (ia < lenA && a[ia].isDigit()) ia++
                val startB = ib
                while (ib < lenB && b[ib].isDigit()) ib++

                var nzA = startA
                while (nzA < ia && a[nzA] == '0') nzA++
                var nzB = startB
                while (nzB < ib && b[nzB] == '0') nzB++

                val sigLenA = ia - nzA
                val sigLenB = ib - nzB
                if (sigLenA != sigLenB) return sigLenA - sigLenB

                for (k in 0 until sigLenA) {
                    val diff = a[nzA + k].compareTo(b[nzB + k])
                    if (diff != 0) return diff
                }

                // Tie-break identical numeric values by raw digit length so "01" != "1" deterministically.
                val rawLenDiff = (ia - startA) - (ib - startB)
                if (rawLenDiff != 0) return rawLenDiff
            } else {
                val diff = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (diff != 0) return diff
                ia++
                ib++
            }
        }
        return (lenA - ia) - (lenB - ib)
    }
}

class ImageRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val contentResolver = context.contentResolver

    private val supportedExtensions = setOf("png", "jpg", "jpeg", "bmp", "webp")

    // --- Preferences ---

    fun getSavedPassword(): String =
        prefs.getString(KEY_PASSWORD, CPMaskProcessor.DEFAULT_PASSWORD)
            ?: CPMaskProcessor.DEFAULT_PASSWORD

    fun savePassword(password: String) {
        prefs.edit().putString(KEY_PASSWORD, password).apply()
    }

    fun getPasswordHistory(): List<String> {
        val raw = prefs.getString(KEY_PASSWORD_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i)
                    if (value.isNotEmpty()) add(value)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addPasswordToHistory(password: String): List<String> {
        if (password.isBlank()) return getPasswordHistory()
        val updated = buildList {
            add(password)
            for (existing in getPasswordHistory()) {
                if (!existing.equals(password, ignoreCase = false) && size < MAX_PASSWORD_HISTORY) {
                    add(existing)
                }
            }
        }
        savePasswordHistory(updated)
        return updated
    }

    fun removePasswordFromHistory(password: String): List<String> {
        val updated = getPasswordHistory().filterNot { it == password }
        savePasswordHistory(updated)
        return updated
    }

    private fun savePasswordHistory(history: List<String>) {
        val arr = JSONArray()
        history.forEach { arr.put(it) }
        prefs.edit().putString(KEY_PASSWORD_HISTORY, arr.toString()).apply()
    }

    fun getPersistedInputFolderUri(): Uri? =
        getPersistedUriIfValid(KEY_INPUT_FOLDER_URI, requireWrite = false)

    fun saveInputFolderUri(uri: Uri?) {
        prefs.edit().putString(KEY_INPUT_FOLDER_URI, uri?.toString()).apply()
    }

    fun getPersistedOutputFolderUri(): Uri? =
        getPersistedUriIfValid(KEY_OUTPUT_FOLDER_URI, requireWrite = true)

    fun saveOutputFolderUri(uri: Uri?) {
        prefs.edit().putString(KEY_OUTPUT_FOLDER_URI, uri?.toString()).apply()
    }

    fun getLastPageForFolder(folderUri: Uri): Int =
        prefs.getInt(KEY_LAST_PAGE_PREFIX + folderUri.toString(), 0).coerceAtLeast(0)

    fun saveLastPageForFolder(folderUri: Uri, page: Int) {
        prefs.edit().putInt(KEY_LAST_PAGE_PREFIX + folderUri.toString(), page.coerceAtLeast(0)).apply()
    }

    private fun getPersistedUriIfValid(key: String, requireWrite: Boolean): Uri? {
        val raw = prefs.getString(key, null) ?: return null
        val uri = Uri.parse(raw)
        val hasPermission = contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == uri && if (requireWrite) perm.isWritePermission else perm.isReadPermission
        }
        return if (hasPermission) uri else null
    }

    fun takeFolderPermission(uri: Uri, writeAccess: Boolean) {
        val flags = if (writeAccess) {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Best-effort persistence; some providers may only grant temporary access.
        }
    }

    fun getDisplayName(uri: Uri): String {
        if (DocumentsContract.isTreeUri(uri)) {
            val docName = DocumentFile.fromTreeUri(context, uri)?.name
            if (!docName.isNullOrBlank()) return docName
        }
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: uri.lastPathSegment ?: "画像"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "画像"
        }
    }

    // --- Fast folder listing ---

    suspend fun listImagesInFolder(treeUri: Uri): List<ImageEntry> = withContext(Dispatchers.IO) {
        val queried = queryImagesFast(treeUri)
        val entries = queried ?: listImagesFallback(treeUri)
        entries.sortedWith { a, b -> NaturalSort.compare(a.name, b.name) }
    }

    private fun queryImagesFast(treeUri: Uri): List<ImageEntry>? {
        return try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val results = mutableListOf<ImageEntry>()
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idCol < 0 || nameCol < 0) return null

                while (cursor.moveToNext()) {
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue

                    val name = cursor.getString(nameCol) ?: continue
                    if (!isSupportedImage(name, mime)) continue

                    val docId = cursor.getString(idCol) ?: continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    results.add(ImageEntry(uri = docUri, name = name, mimeType = mime))
                }
            } ?: return null
            results
        } catch (_: Exception) {
            null
        }
    }

    private fun listImagesFallback(treeUri: Uri): List<ImageEntry> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        return root.listFiles().mapNotNull { file ->
            val name = file.name ?: return@mapNotNull null
            if (!file.isFile || !isSupportedImage(name, file.type)) return@mapNotNull null
            ImageEntry(uri = file.uri, name = name, mimeType = file.type)
        }
    }

    private fun isSupportedImage(name: String, mimeType: String?): Boolean {
        if (mimeType != null && mimeType.startsWith("image/")) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in supportedExtensions
    }

    // --- Bitmap loading ---

    suspend fun loadMutableBitmap(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val options = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    // --- Saving ---

    suspend fun findExistingFileUri(folderUri: Uri, targetName: String): Uri? =
        withContext(Dispatchers.IO) {
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(folderUri)
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, treeDocId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                )
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol =
                        cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    if (idCol < 0 || nameCol < 0) return@use null

                    while (cursor.moveToNext()) {
                        val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        val name = cursor.getString(nameCol)
                        if (name.equals(targetName, ignoreCase = true)) {
                            val docId = cursor.getString(idCol) ?: continue
                            return@use DocumentsContract.buildDocumentUriUsingTree(folderUri, docId)
                        }
                    }
                    null
                }
            } catch (_: Exception) {
                DocumentFile.fromTreeUri(context, folderUri)?.findFile(targetName)?.uri
            }
        }

    suspend fun saveBitmapToFolder(
        bitmap: Bitmap,
        folderUri: Uri,
        originalFileName: String,
        overwriteExisting: Boolean = false,
        knownExistingUri: Uri? = null,
        allowDuplicateRename: Boolean = false
    ): SaveResult = withContext(Dispatchers.IO) {
        try {
            val baseName = originalFileName.substringBeforeLast('.').ifBlank { "image" }
            val targetName = "$baseName.png"

            if (!allowDuplicateRename) {
                val existingUri = knownExistingUri ?: findExistingFileUri(folderUri, targetName)
                if (existingUri != null) {
                    if (!overwriteExisting) {
                        return@withContext SaveResult.AlreadyExists(existingUri, targetName)
                    }
                    writePngToUri(bitmap, existingUri, mode = "rwt")
                    return@withContext SaveResult.Saved(targetName, overwritten = true)
                }
            }

            val root = DocumentFile.fromTreeUri(context, folderUri)
                ?: return@withContext SaveResult.Error("保存先フォルダにアクセスできません")
            val newFile = root.createFile("image/png", targetName)
                ?: return@withContext SaveResult.Error("ファイルの作成に失敗しました")
            writePngToUri(bitmap, newFile.uri, mode = "w")
            SaveResult.Saved(newFile.name ?: targetName, overwritten = false)
        } catch (e: Exception) {
            SaveResult.Error(e.message ?: "保存に失敗しました")
        }
    }

    private fun writePngToUri(bitmap: Bitmap, uri: Uri, mode: String) {
        val stream = contentResolver.openOutputStream(uri, mode)
            ?: throw IOException("出力ストリームを開けませんでした")
        stream.use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IOException("PNG圧縮に失敗しました")
            }
        }
    }

    suspend fun prepareShareUri(bitmap: Bitmap, fileName: String): Uri? =
        withContext(Dispatchers.IO) {
            try {
                val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                val safeBase = fileName.substringBeforeLast('.')
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .ifBlank { "cpmask_image" }
                val outFile = File(dir, "$safeBase.png")
                outFile.outputStream().use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        return@withContext null
                    }
                }
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    outFile
                )
            } catch (_: Exception) {
                null
            }
        }

    companion object {
        private const val PREFS_NAME = "app_prefs"
        private const val KEY_PASSWORD = "saved_password"
        private const val KEY_PASSWORD_HISTORY = "password_history"
        private const val KEY_INPUT_FOLDER_URI = "input_folder_uri"
        private const val KEY_OUTPUT_FOLDER_URI = "output_folder_uri"
        private const val KEY_LAST_PAGE_PREFIX = "last_page_"
        private const val MAX_PASSWORD_HISTORY = 10
    }
}
