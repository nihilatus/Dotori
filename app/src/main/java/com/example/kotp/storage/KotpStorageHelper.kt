package com.example.kotp.storage

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 零多餘權限檔案與媒體存取工具（SAF + MediaStore + FileProvider）。
 */
object KotpStorageHelper {

    data class ImportedMarkdown(
        val filename: String,
        val content: String
    )

    suspend fun readMarkdownFromUri(context: Context, uri: Uri): ImportedMarkdown =
        withContext(Dispatchers.IO) {
            var displayName: String? = null
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        if (!name.isNullOrBlank()) displayName = name
                    }
                }
            val resolvedName = displayName
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "document.md"
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("無法讀取選取的檔案")
            ImportedMarkdown(
                filename = resolvedName,
                content = bytes.toString(Charsets.UTF_8)
            )
        }

    suspend fun writeMarkdownToUri(context: Context, uri: Uri, content: String) =
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("無法寫入目標檔案")
        }

    suspend fun decodeBitmapFromUri(context: Context, uri: Uri): Bitmap =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val maxEdge = maxOf(info.size.width, info.size.height)
                    // 保留足夠高解析度供 3×3 / 4×4 細密點陣解碼，同時避免超大型相片 OOM
                    if (maxEdge > 3600) {
                        val scale = 3600.0 / maxEdge
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            } else {
                val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, optsBounds)
                }
                val maxEdge = maxOf(optsBounds.outWidth, optsBounds.outHeight)
                var sample = 1
                while (maxEdge / sample > 3600) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: throw IllegalStateException("無法解碼選取的圖片")
            }
        }

    /**
     * 將單張或多張 KOTP PNG 儲存至系統相簿（Pictures/KOTP）。
     */
    suspend fun saveBitmapsToGallery(
        context: Context,
        pages: List<Pair<String, Bitmap>>
    ): Int = withContext(Dispatchers.IO) {
        var saved = 0
        val resolver = context.contentResolver
        for ((displayName, bitmap) in pages) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/KOTP")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: continue
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                }
                saved++
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        saved
    }

    /**
     * 透過 FileProvider 分享單張或多張 KOTP PNG。
     */
    suspend fun buildShareImagesIntent(
        context: Context,
        pages: List<Pair<String, Bitmap>>
    ): Intent = withContext(Dispatchers.IO) {
        val shareDir = File(context.cacheDir, "kotp_share").apply { mkdirs() }
        // 清理舊暫存檔避免佔用空間
        shareDir.listFiles()?.forEach { it.delete() }

        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList<Uri>(pages.size)
        for ((name, bitmap) in pages) {
            val safeName = name.replace(Regex("[^A-Za-z0-9._\\-\\u4E00-\\u9FFF]"), "_")
            val file = File(shareDir, safeName)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            uris.add(FileProvider.getUriForFile(context, authority, file))
        }

        if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/png"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    /**
     * 透過 FileProvider 分享還原後的 .md 檔案。
     */
    suspend fun buildShareMarkdownIntent(
        context: Context,
        filename: String,
        content: String
    ): Intent = withContext(Dispatchers.IO) {
        val shareDir = File(context.cacheDir, "kotp_share").apply { mkdirs() }
        val safeName = filename.ifBlank { "restored.md" }
            .let { if (it.endsWith(".md", ignoreCase = true)) it else "$it.md" }
        val file = File(shareDir, safeName)
        file.writeText(content, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, safeName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
