package app.twining

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import app.twining.core.Clip
import app.twining.core.SafeName
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Puts received things where Android apps can reach them. */
class Inbox(private val context: Context) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    fun text(s: String) = clipboard.setPrimaryClip(ClipData.newPlainText("Twining", s))

    fun image(clip: Clip) {
        val dir = File(context.cacheDir, "clip").apply { deleteRecursively(); mkdirs() }
        val name = SafeName.clean(clip.name)
        val file = File(dir, name).apply { writeBytes(clip.data) }
        val uri = FileProvider.getUriForFile(context, "app.twining.files", file)
        clipboard.setPrimaryClip(ClipData("Twining", arrayOf(clip.mime), ClipData.Item(uri)))
        save(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_PICTURES, name, clip.mime, clip.data.inputStream())
    }

    fun file(part: File, name: String): Uri =
        save(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_DOWNLOADS, name, mimeOf(name), part.inputStream())

    private fun save(collection: Uri, folder: String, name: String, mime: String, data: InputStream): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Twining")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("can't save $name")
        try {
            data.use { i -> resolver.openOutputStream(uri)!!.use { o -> i.copyTo(o, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    companion object {
        fun mimeOf(name: String) =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    }
}
