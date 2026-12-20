package dev.up2tv

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream

private const val DOWNLOAD_PATH = "Download/Up2TV/"

data class Download(val uri: Uri, val name: String, val bytes: Long, val modified: Long)

/** 只列出目标子目录内已完成的文件，保留系统 URI 供打开和删除。 */
@Suppress("DEPRECATION")
fun Context.listDownloads(): List<Download> {
    if (Build.VERSION.SDK_INT < 29) {
        val folder = File(Environment.getExternalStorageDirectory(), DOWNLOAD_PATH)
        return folder.listFiles().orEmpty().filter {
            it.isFile && !it.isHidden && it.canonicalFile.parentFile == folder.canonicalFile
        }.sortedByDescending { it.lastModified() }.map {
            Download(FileProvider.getUriForFile(this, "$packageName.files", it), it.name, it.length(), it.lastModified())
        }
    }

    val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
    val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
    return contentResolver.query(collection, columns, selection, arrayOf(DOWNLOAD_PATH),
        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(Download(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                    cursor.getString(1), cursor.getLong(2), cursor.getLong(3) * 1000))
            }
        }
    } ?: throw IOException()
}

/** 普通文件直接写入公共下载目录，完整接收后才发布。 */
@Suppress("DEPRECATION")
fun Context.saveDownload(name: String, write: (OutputStream) -> Unit) {
    if (Build.VERSION.SDK_INT < 29) {
        val folder = File(Environment.getExternalStorageDirectory(), DOWNLOAD_PATH)
        val file = writeDownload(folder, name, write)
        MediaScannerConnection.scanFile(this, arrayOf(file.path), null, null)
        return
    }

    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.RELATIVE_PATH, DOWNLOAD_PATH)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
        val extension = name.substringAfterLast('.', "").lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.let {
            put(MediaStore.MediaColumns.MIME_TYPE, it)
        }
    }
    val uri = contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        ?: throw IOException()
    var published = false
    try {
        val output = contentResolver.openOutputStream(uri) ?: throw IOException()
        output.use(write)
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        published = contentResolver.update(uri, values, null, null) == 1
        if (!published) throw IOException()
    } finally {
        if (!published) contentResolver.delete(uri, null, null)
    }
}

/** Android 6–9 没有待发布状态，用临时文件接收，并独占创建目标以避免覆盖同名文件。 */
internal fun writeDownload(folder: File, name: String, write: (OutputStream) -> Unit): File {
    if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
    val partial = File.createTempFile(".upload-", ".part", folder)
    try {
        partial.outputStream().use(write)
        val stem = name.substringBeforeLast('.')
        val suffix = name.removePrefix(stem)
        var target = File(folder, name)
        var index = 1
        while (!target.createNewFile()) {
            target = File(folder, "$stem (${index++})$suffix")
        }
        if (!partial.renameTo(target)) {
            target.delete()
            throw IOException()
        }
        return target
    } finally {
        partial.delete()
    }
}
