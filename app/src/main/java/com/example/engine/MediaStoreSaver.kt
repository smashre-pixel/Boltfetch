package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.util.Formatters
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class SavedFileResult(
    val uriString: String,
    val displayPath: String,
    val finalFileName: String,
)

object MediaStoreSaver {

    private const val SUBFOLDER = "BoltFetch"
    private const val BUFFER_SIZE = 128 * 1024

    fun saveCompletedFile(
        context: Context,
        sourceFile: File,
        desiredFileName: String,
        mimeType: String,
    ): SavedFileResult {
        val safeName = Formatters.sanitizeFileName(desiredFileName)
        val resolvedMime = if (mimeType.isBlank() || mimeType == "application/octet-stream") {
            Formatters.guessMimeType(safeName)
        } else {
            mimeType
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = resolver.insert(collection, values)
            if (uri != null) {
                try {
                    val outStream = resolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Cannot open MediaStore output stream")
                    outStream.use { out ->
                        FileInputStream(sourceFile).use { input ->
                            val buf = ByteArray(BUFFER_SIZE)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                out.write(buf, 0, read)
                            }
                            out.flush()
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return SavedFileResult(
                        uriString = uri.toString(),
                        displayPath = "Downloads/$SUBFOLDER/$safeName",
                        finalFileName = safeName,
                    )
                } catch (_: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }

        // Fallback for API 24-28 or if MediaStore insert fails
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "downloads"),
            SUBFOLDER,
        )
        if (!dir.exists()) dir.mkdirs()
        var target = File(dir, safeName)
        if (target.exists()) {
            val base = safeName.substringBeforeLast('.')
            val ext = safeName.substringAfterLast('.', "")
            target = File(dir, if (ext.isNotBlank()) "${base}_${System.currentTimeMillis() % 10000}.$ext" else "${base}_${System.currentTimeMillis() % 10000}")
        }
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(BUFFER_SIZE)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read)
                }
                out.flush()
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        return SavedFileResult(
            uriString = uri.toString(),
            displayPath = "Downloads/$SUBFOLDER/${target.name}",
            finalFileName = target.name,
        )
    }

    fun openFile(context: Context, uriString: String, mimeType: String): Boolean {
        return runCatching {
            val uri = Uri.parse(uriString)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Open with").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        }.getOrDefault(false)
    }

    fun shareFile(context: Context, uriString: String, mimeType: String, title: String): Boolean {
        return runCatching {
            val uri = Uri.parse(uriString)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TITLE, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share file").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        }.getOrDefault(false)
    }

    fun deleteSavedFile(context: Context, uriString: String?) {
        if (uriString.isNullOrBlank()) return
        runCatching {
            context.contentResolver.delete(Uri.parse(uriString), null, null)
        }
    }
}
