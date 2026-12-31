package app.twining

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.twining.core.PairLink
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : ComponentActivity() {
    private var busy by mutableStateOf(false)
    private var show by mutableStateOf<Show?>(null)
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { look() }
    private val prefs by lazy { Prefs(this) }
    private val updater get() = (application as App).updater
    private var autoUpdate by mutableStateOf(true)
    private var first: String? = null
    private var tip by mutableStateOf<Tip?>(null)
    private var folder by mutableStateOf<String?>(null)
    private var noticed by mutableStateOf(false)
    private var suggestHiding by mutableStateOf(true)
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) startActivity(SendActivity.files(this, it)) }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) saveTo(it) }
    private val scanner by lazy {
        GmsBarcodeScanning.getClient(this, GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (!link.paired) {
            // Fetches the scanner early so the first scan opens at once.
            ModuleInstall.getClient(this).installModules(ModuleInstallRequest.newBuilder().addApi(scanner).build())
        }
        folder = prefs.folder?.second
        autoUpdate = prefs.autoUpdate
        suggestHiding = prefs.suggestHiding
        if (prefs.suggestTile) tip = Tip.ADD_TILE
        val seen = getSharedPreferences("app", MODE_PRIVATE)
        if (!link.paired && !seen.getBoolean("welcomed", false)) {
            enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
            show = Show(this)
        }
        setContent {
            show?.let {
                fun leave() {
                    it.sound.release()
                    show = null
                    enableEdgeToEdge()
                }
                Welcome(it, link.state, busy, ::scan, watched = { seen.edit().putBoolean("welcomed", true).apply() }, phones = { first = ADD; leave() }, finish = ::leave)
            } ?: Screen(
                link.state, busy, Choices(folder, autoUpdate, updater.ready, updater.status, if (noticed && suggestHiding) Tip.HIDE_NOTICE else tip, noticed),
                Actions(
                    scan = ::scan,
                    show = link::showCode,
                    pause = { link.setPaused(!link.paused) },
                    send = { startActivity(SendActivity.clipboard(this)); teach() },
                    files = { runCatching { pickFiles.launch(arrayOf("*/*")) } },
                    folder = { runCatching { pickFolder.launch(null) } },
                    downloads = { saveTo(null) },
                    auto = { prefs.autoUpdate = !autoUpdate; autoUpdate = prefs.autoUpdate },
                    check = updater::check,
                    update = { updater.install(this) },
                    cancel = link::cancel,
                    unpair = link::unpair,
                    rename = link::rename,
                    label = link::label,
                    tile = if (Build.VERSION.SDK_INT >= 33) ::addTile else null,
                    closeTip = { if (noticed && suggestHiding) { prefs.suggestHiding = false; suggestHiding = false } else closeTip() },
                    hide = { runCatching { startActivity(LinkService.noticeSettings(this)) } },
                ),
                first,
            )
            val before = remember { link.state.pairings }
            LaunchedEffect(link.state.pairings) { if (link.state.pairings != before && Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        opened(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        opened(intent)
    }

    private fun opened(intent: Intent?) {
        debugPair(intent)
    }

    override fun onStart() {
        super.onStart()
        link.watched = true
        show?.sound?.resume()
        if (link.paired) {
            LinkService.start(this)
            link.poke()
        }
        updater.resume()
        updater.tick()
    }

    /** The tile can be added from the shade, which covers this screen without stopping it. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && tip == Tip.ADD_TILE && prefs.hasTile) closeTip()
        if (hasFocus) look()
    }

    override fun onStop() {
        link.watched = false
        show?.sound?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        show?.sound?.release()
        super.onDestroy()
    }

    /** The service makes the channel, so there is nothing to hide before the first pairing. */
    private fun look() { noticed = link.paired && LinkService.noticed(this) }

    private fun saveTo(tree: Uri?) {
        prefs.choose(tree)
        folder = prefs.folder?.second
    }

    private fun scan() {
        link.notice(null)
        scanner.startScan()
            .addOnSuccessListener { pair(it.rawValue.orEmpty()) }
            .addOnFailureListener { link.notice("The scanner isn't ready yet. Check your internet connection and try again in a minute.") }
    }

    private fun pair(text: String) {
        val code = PairLink.parse(text) ?: return link.notice("That isn't a Twining code. Open Twining on your other device and scan the code there.")
        busy = true
        link.pair(code) { busy = false }
    }

    /** Emulators have no camera to point at a Mac, so test builds also take the code from adb. */
    private fun debugPair(intent: Intent?) {
        if (BuildConfig.ADB_PAIRING) intent?.getStringExtra("pair")?.let { intent.removeExtra("pair"); pair(it) }
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT >= 33) getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, SendTile::class.java), getString(R.string.app_name), Icon.createWithResource(this, R.drawable.ic_twine), mainExecutor,
        ) {
            when (it) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> closeTip()
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> {
                    prefs.hasTile = true
                    closeTip()
                }
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                    prefs.hasTile = true
                    closeTip()
                    Toast.makeText(this, "Twining is already in Quick Settings", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Sending from the app is the moment to show that the tile does the same. */
    private fun teach() {
        if (tip != null) return
        val lesson = if (prefs.hasTile) Tip.USE_TILE else Tip.ADD_TILE
        if (prefs.firstTime(lesson)) tip = lesson
    }

    private fun closeTip() {
        prefs.suggestTile = false
        tip = null
    }
}
