package app.twining

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

enum class Tip { ADD_TILE, USE_TILE }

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

    /** Suggested until the tile is added or the suggestion is closed. */
    var suggestTile: Boolean
        get() = store.getBoolean("suggestTile", true)
        set(v) = store.edit().putBoolean("suggestTile", v).apply()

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
