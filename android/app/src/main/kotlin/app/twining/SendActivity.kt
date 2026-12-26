package app.twining

import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.twining.core.Clip
import app.twining.core.FileReader
import app.twining.core.Source
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

/** Invisible. Reads the clipboard once it has focus, which Android requires, or takes shared items. */
class SendActivity : ComponentActivity() {
    private var handled = false
    private var asking = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        if (link.paired) LinkService.start(this)
        when (intent.action) {
            Intent.ACTION_PROCESS_TEXT -> text(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
            Intent.ACTION_SEND -> uri()?.let { items(listOf(it)) } ?: text(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
            Intent.ACTION_SEND_MULTIPLE -> items(uris())
            else -> clip()
        }
    }

    private fun clip() {
        val item = getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }
        val uris = item?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()
        if (uris.isNotEmpty()) items(uris) else text(item?.getItemAt(0)?.coerceToText(this))
    }

    private fun text(s: CharSequence?) {
        if (s.isNullOrEmpty()) return finish("Nothing to send")
        link.send(Clip("text", "text/plain", "Text", s.toString().toByteArray())) { finish(sent(it)) }
    }

    /** Paused devices don't count, so one that is away or paused can be the only one left. */
    private fun sent(n: Int): String {
        val name = link.state.devices.singleOrNull { it.connected }?.name
        return if (n == 0) link.blocked() ?: "That didn't arrive. Try again." else if (n == 1) "Sent to ${name ?: "1 device"}" else "Sent to $n devices"
    }

    private fun items(uris: List<Uri>) {
        link.blocked()?.let { return finish(it) }
        thread {
            // Shared or picked photos travel as files, so the computer saves them. Copied ones go clipboard to clipboard.
            val single = uris.singleOrNull()?.takeIf { foreign(it) && intent.action == CLIPBOARD }
            val image = single?.takeIf { contentResolver.getType(it)?.startsWith("image/") == true }?.let(::asImage)
            runOnUiThread { if (image != null) link.send(image) { finish(sent(it)) } else choose(uris.filter(::foreign)) }
        }
    }

    private fun choose(uris: List<Uri>) {
        if (uris.isEmpty()) return finish("Can't read that file")
        val connected = link.state.devices.filter { it.connected }
        if (connected.size < 2) return files(uris, connected.map { it.id })
        val name = if (uris.size == 1) runCatching { describe(uris[0]).first }.getOrDefault("1 file") else "${uris.size} files"
        asking = true
        link.choosing = true
        enableEdgeToEdge(SystemBarStyle.dark(0))
        setContent {
            SendTo(name, link.state.devices, Prefs(this).targets, { asking = false; link.choosing = false; finish(null) }) { to ->
                asking = false
                link.choosing = false
                Prefs(this).targets = to
                files(uris, to)
            }
        }
    }

    private fun files(uris: List<Uri>, to: Collection<String>) {
        val names = link.state.devices.filter { it.id in to }
        if (names.isEmpty()) return finish(link.blocked() ?: "That didn't arrive. Try again.")
        thread {
            val sources = uris.mapNotNull { runCatching { source(it) }.getOrNull() }
            link.send(sources, to)
            runOnUiThread { finish(if (sources.isEmpty()) "Can't read that file" else "Sending to ${names.singleOrNull()?.name ?: "${names.size} devices"}") }
        }
    }

    /** Leaving the list counts as no. */
    override fun onStop() {
        super.onStop()
        if (asking) { asking = false; link.choosing = false; finish(null) }
    }

    /** Null if it is too large for the clipboard and should travel as a file. */
    private fun asImage(uri: Uri): Clip? = runCatching {
        val (name, size) = describe(uri)
        if (size !in 1..MAX_IMAGE) return null
        val mime = contentResolver.getType(uri)!!
        val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        if (mime in listOf("image/png", "image/jpeg")) return Clip("image", mime, name, bytes)
        val png = File.createTempFile("send", ".png", cacheDir)
        try {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (png.length() > MAX_IMAGE) return null
            Clip("image", "image/png", name.substringBeforeLast('.') + ".png", png.readBytes())
        } finally {
            png.delete()
        }
    }.getOrNull()

    private fun source(uri: Uri): Source {
        // Opened now because our permission to read it ends when this activity closes.
        val fd = contentResolver.openFileDescriptor(uri, "r")!!
        val (name, _) = describe(uri)
        val mime = contentResolver.getType(uri) ?: Inbox.mimeOf(name)
        if (fd.statSize >= 0 && runCatching { FileInputStream(fd.fileDescriptor).channel.position(0) }.isSuccess) {
            val file = FileInputStream(fd.fileDescriptor).channel
            return Source(name, mime, fd.statSize, release = { fd.close() }) { FileReader(file) }
        }
        val copy = File(outgoing(this).apply { mkdirs() }, UUID.randomUUID().toString())
        try {
            fd.use { FileInputStream(it.fileDescriptor).use { i -> copy.outputStream().use(i::copyTo) } }
        } catch (e: IOException) {
            copy.delete()
            throw e
        }
        return Source(name, mime, copy.length(), release = { copy.delete() }) { copy.inputStream() }
    }

    /** Other apps can call this activity, so never let a link point at our own private files. */
    private fun foreign(uri: Uri) = uri.scheme == ContentResolver.SCHEME_CONTENT

    private fun describe(uri: Uri): Pair<String, Long> {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) return (it.getString(0) ?: "file") to (if (it.isNull(1)) -1 else it.getLong(1))
        }
        return (uri.lastPathSegment ?: "file") to -1
    }

    @Suppress("DEPRECATION")
    private fun uri(): Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun uris(): List<Uri> = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()

    private fun finish(message: String?) {
        if (message != null) Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val CLIPBOARD = "app.twining.CLIPBOARD"
        private const val MAX_IMAGE = 25_000_000L
        fun outgoing(context: Context) = File(context.cacheDir, "outgoing")
        fun clipboard(context: Context) = Intent(context, SendActivity::class.java).setAction(CLIPBOARD)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        fun files(context: Context, uris: List<Uri>) = Intent(context, SendActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    }
}

class SendTile : TileService() {
    override fun onTileAdded() = added()

    override fun onTileRemoved() {
        Prefs(this).hasTile = false
    }

    private fun added() = Prefs(this).run {
        hasTile = true
        suggestTile = false
    }

    override fun onStartListening() {
        // Only runs while the tile is in Quick Settings, so this also covers tiles added before the suggestion existed.
        added()
        qsTile?.run {
            state = if (link.blocked() == null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = "Send clipboard"
            updateTile()
        }
    }

    override fun onClick() {
        val i = SendActivity.clipboard(this)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}
