package com.landrop.server

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.landrop.security.SafeFileName
import kotlinx.coroutines.CancellationException
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.landrop.model.SharedFile
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

object FileManager {

    // 线程安全的待分享文件列表
    private val files = CopyOnWriteArrayList<SharedFile>()
    private val receivedFiles = CopyOnWriteArrayList<SharedFile>()

    var onFilesChangedListener: (() -> Unit)? = null

    fun getFiles(): List<SharedFile> = files.toList()

    fun getReceivedFiles(): List<SharedFile> = receivedFiles.toList()

    fun getFileById(id: String): SharedFile? = files.firstOrNull { it.id == id } ?: receivedFiles.firstOrNull { it.id == id }

    fun addFile(context: Context, uri: Uri): SharedFile {
        val resolver = context.contentResolver
        var name = "unknown_${System.currentTimeMillis()}"
        var size: Long = 0
        var mimeType = resolver.getType(uri) ?: "application/octet-stream"

        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex != -1) {
                    val n = cursor.getString(nameIndex)
                    if (!n.isNullOrBlank()) name = n
                }
                if (sizeIndex != -1) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }

        val existing = files.firstOrNull { it.uri == uri }
        if (existing != null) {
            return existing
        }

        val file = SharedFile(
            id = UUID.randomUUID().toString(),
            name = name,
            size = size,
            mimeType = mimeType,
            uri = uri
        )
        files.add(file)
        onFilesChangedListener?.invoke()
        SseHub.publish("files")
        return file
    }

    fun removeFile(id: String) {
        files.removeAll { it.id == id }
        receivedFiles.removeAll { it.id == id }
        onFilesChangedListener?.invoke()
        SseHub.publish("files")
    }

    fun clearAll() {
        files.clear()
        receivedFiles.clear()
        onFilesChangedListener?.invoke()
        SseHub.publish("files")
    }

    /** 只清空"我要分享的"列表，保留已接收文件 (供 /api/files/clear 使用) */
    fun clearSharedOnly() {
        files.clear()
        onFilesChangedListener?.invoke()
        SseHub.publish("files")
    }

    /**
     * 在目标目录里挑一个不会覆盖既有文件的文件名：
     * name.ext -> name (1).ext -> name (2).ext
     */
    private fun reserveFile(dir: File, fileName: String): File {
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) { "无法创建下载目录" }
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (index in 0..9999) {
            val name = if (index == 0) fileName else "$stem ($index)$ext"
            val next = File(dir, name)
            if (next.createNewFile()) return next
        }
        error("同名文件过多，请整理下载目录后重试")
    }

    /**
     * 流式保存到下载目录。接收到的文件不自动加入全房间共享列表。
     */
    fun cacheLegacyUpload(context: Context, originalName: String, input: InputStream): SharedFile? {
        val directory = File(context.cacheDir, "legacy-uploads").apply { mkdirs() }
        val target = reserveFile(directory, SafeFileName.sanitize(originalName))
        return try {
            val size = FileOutputStream(target).use { input.copyTo(it) }
            SharedFile(UUID.randomUUID().toString(), target.name, size, "application/octet-stream", Uri.fromFile(target)).also { receivedFiles.add(0, it); onFilesChangedListener?.invoke() }
        } catch (error: Exception) { target.delete(); throw error }
    }

    private fun resolveMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isBlank() || ext == fileName.lowercase()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "apk" -> "application/vnd.android.package-archive"
                "json" -> "application/json"
                "log", "md", "yml", "yaml", "ini", "cfg", "csv", "txt" -> "text/plain"
                else -> "application/octet-stream"
            }
    }

    private fun saveToDirectory(dir: File, fileName: String, inputStream: InputStream, mimeType: String): SharedFile {
        val id = UUID.randomUUID().toString()
        val targetFile = reserveFile(dir, fileName)
        var writtenBytes = 0L
        try {
            FileOutputStream(targetFile).use { out ->
                writtenBytes = inputStream.copyTo(out, bufferSize = 65536)
            }
        } catch (e: Exception) {
            runCatching { targetFile.delete() }
            throw e
        }
        val sharedFile = SharedFile(
            id = id,
            name = targetFile.name,
            size = writtenBytes,
            mimeType = mimeType,
            uri = Uri.fromFile(targetFile)
        )
        receivedFiles.add(0, sharedFile)
        onFilesChangedListener?.invoke()
        SseHub.publish("files")
        return sharedFile
    }

    /**
     * 流式保存接收/下载的文件；优先写入系统「下载/WenBox」，异常时自动回退应用外部下载目录并保留真实错误信息。
     */
    fun saveIncomingFileOrThrow(context: Context, originalName: String, inputStream: InputStream): SharedFile {
        val fileName = SafeFileName.sanitize(originalName)
        val mimeType = resolveMimeType(fileName)
        val id = UUID.randomUUID().toString()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WenBox")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            if (uri != null) {
                try {
                    var writtenBytes = 0L
                    checkNotNull(resolver.openOutputStream(uri)) { "无法写入系统下载目录" }.use { out ->
                        writtenBytes = inputStream.copyTo(out, bufferSize = 65536)
                    }
                    val finishValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    // 部分定制 ROM 在文件已落盘后可能返回 0，不再误删已完成写入的文件
                    runCatching { resolver.update(uri, finishValues, null, null) }

                    var actualName = fileName
                    runCatching {
                        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                c.getString(0)?.takeIf { it.isNotBlank() }?.let { actualName = it }
                            }
                        }
                    }

                    val sharedFile = SharedFile(
                        id = id,
                        name = actualName,
                        size = writtenBytes,
                        mimeType = resolver.getType(uri) ?: mimeType,
                        uri = uri
                    )
                    receivedFiles.add(0, sharedFile)
                    onFilesChangedListener?.invoke()
                    SseHub.publish("files")
                    return sharedFile
                } catch (e: CancellationException) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            }
            // MediaStore 在部分机型或存储异常时可能返回 null，自动回退应用外部下载目录避免直接失败
            val fallbackRoot = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            return saveToDirectory(File(fallbackRoot, "WenBox"), fileName, inputStream, mimeType)
        }

        val canWritePublic = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val root = if (canWritePublic && Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } else {
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        }
        return saveToDirectory(File(root, "WenBox"), fileName, inputStream, mimeType)
    }

    fun saveIncomingFile(context: Context, originalName: String, inputStream: InputStream): SharedFile? {
        return try {
            saveIncomingFileOrThrow(context, originalName, inputStream)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
