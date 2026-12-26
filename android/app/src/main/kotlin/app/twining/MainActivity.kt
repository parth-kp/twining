package app.twining

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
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
        val seen = getSharedPreferences("app", MODE_PRIVATE)
        if (!link.paired && !seen.getBoolean("welcomed", false)) {
            enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
            show = Show(this)
        }
        setContent {
            show?.let {
                Welcome(it, link.state, busy, ::scan, watched = { seen.edit().putBoolean("welcomed", true).apply() }) {
                    it.sound.release()
                    show = null
                    enableEdgeToEdge()
                }
            } ?: Screen(
                link.state, busy,
                Actions(
                    scan = ::scan,
                    pause = { link.setPaused(!link.state.paused) },
                    send = { startActivity(SendActivity.clipboard(this)) },
                    cancel = link::cancelTransfer,
                    unpair = link::unpair,
                    tile = if (Build.VERSION.SDK_INT >= 33) ::addTile else null,
                ),
            )
        }
        debugPair(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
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

    private fun scan() {
        link.notice(null)
        scanner.startScan()
            .addOnSuccessListener { pair(it.rawValue.orEmpty()) }
            .addOnFailureListener { link.notice("The scanner isn't ready yet. Check your internet connection and try again in a minute.") }
    }

    private fun pair(text: String) {
        val code = PairLink.parse(text) ?: return link.notice("That isn't a Twining code. Open Twining in the Mac menu bar and scan the code there.")
        busy = true
        link.pair(code) { ok ->
            busy = false
            if (ok && Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Emulators have no camera to point at a Mac, so test builds also take the code from adb. */
    private fun debugPair(intent: Intent?) {
        if (BuildConfig.ADB_PAIRING) intent?.getStringExtra("pair")?.let { intent.removeExtra("pair"); pair(it) }
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT >= 33) getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, SendTile::class.java), getString(R.string.send_to_mac), Icon.createWithResource(this, R.drawable.ic_twine), mainExecutor,
        ) {}
    }
}
