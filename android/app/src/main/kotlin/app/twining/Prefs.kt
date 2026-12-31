package app.twining

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import app.twining.core.Me
import app.twining.core.shortName

enum class Tip { HIDE_NOTICE, ADD_TILE, USE_TILE }

/** Kept apart from the pairing, which is cleared on unpairing. */
class Prefs(private val context: Context) {
    private val store = context.getSharedPreferences("app", Context.MODE_PRIVATE)

    /** The chosen folder and its name, or null for Downloads. */
    var folder: Pair<Uri, String>?
        get() = store.getString("folder", null)?.let { Uri.parse(it) to (store.getString("folderName", null) ?: "Chosen folder") }
        private set(v) = store.edit().putString("folder", v?.first?.toString()).putString("folderName", v?.second).apply()

    var autoUpdate: Boolean
        get() = store.getBoolean("autoUpdate", true)
        set(v) = store.edit().putBoolean("autoUpdate", v).apply()

    val me get() = Me(name ?: ownName, icon)

    /** Null for the phone's own name. */
    var name: String?
        get() = store.getString("name", null)
        set(v) = store.edit().putString("name", v).apply()

    var icon: String
        get() = store.getString("icon", null) ?: if (context.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"
        set(v) = store.edit().putString("icon", v).apply()

    private val ownName get() = shortName(Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL).ifEmpty { "Phone" }

    /** Kept, so nothing is shared by surprise after a restart. */
    var paused: Boolean
        get() = store.getBoolean("paused", false)
        set(v) = store.edit().putBoolean("paused", v).apply()

    /** The computers files last went to. */
    var targets: Set<String>
        get() = store.getStringSet("targets", null).orEmpty()
        set(v) = store.edit().putStringSet("targets", v).apply()

    /** Suggested until the tile is added or the suggestion is closed. */
    var suggestTile: Boolean
        get() = store.getBoolean("suggestTile", true)
        set(v) = store.edit().putBoolean("suggestTile", v).apply()

    /** Suggested until the notice is hidden or the suggestion is closed. */
    var suggestHiding: Boolean
        get() = store.getBoolean("suggestHiding", true)
        set(v) = store.edit().putBoolean("suggestHiding", v).apply()

    var hasTile: Boolean
        get() = store.getBoolean("hasTile", false)
        set(v) = store.edit().putBoolean("hasTile", v).apply()

    /** True the first time it is asked about [tip], so nobody is taught the same thing twice. */
    fun firstTime(tip: Tip): Boolean = !store.getBoolean("taught$tip", false).also { store.edit().putBoolean("taught$tip", true).apply() }

    fun choose(tree: Uri?) {
        val old = folder?.first
        folder = tree?.let {
            context.contentResolver.takePersistableUriPermission(it, ACCESS)
            it to name(it)
        }
        if (old != null && old != tree) runCatching { context.contentResolver.releasePersistableUriPermission(old, ACCESS) }
    }

    private fun name(tree: Uri): String = runCatching {
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(dir, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "Chosen folder"

    private companion object {
        const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
