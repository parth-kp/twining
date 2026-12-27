package app.twining

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import kotlin.math.floor

internal const val ADD = "add"

/** Shows this phone's code for another phone, and scans anyone else's. */
@Composable
internal fun ColumnScope.AddPage(state: State, busy: Boolean, act: Actions) {
    val view = LocalView.current
    DisposableEffect(Unit) {
        act.show(true)
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false; act.show(false) }
    }
    val c = Colors.current
    Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(16.dp))
        Box(Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(28.dp)).background(Color.White), Alignment.Center) {
            state.code?.let { Qr(it) }
        }
        Spacer(Modifier.height(20.dp))
        Label("Another phone or tablet", 20, FontWeight.SemiBold, align = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        val hint = if (state.offline) "Connect to Wi-Fi or turn on your hotspot to show a code." else "Scan this code with Twining on it. Both need to be on the same Wi-Fi."
        Label(hint, 15, color = c.soft, align = TextAlign.Center)
        Spacer(Modifier.height(28.dp))
        Label("A computer", 20, FontWeight.SemiBold, align = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Label("Open Settings, then Add a device in Twining on it, and scan its code.", 15, color = c.soft, align = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
    }
    state.notice?.let {
        Label(it, 15, align = TextAlign.Center, live = true)
        Spacer(Modifier.height(12.dp))
    }
    BigButton(if (busy) "Pairing…" else "Scan a code", !busy, act.scan)
    Spacer(Modifier.height(12.dp))
}

/** Always dark on white with a wide margin: many scanners can't read the reverse. */
@Composable
private fun Qr(code: String) {
    val m = remember(code) { Encoder.encode(code, ErrorCorrectionLevel.M).matrix }
    Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Pairing code" }) {
        val cell = floor(size.width / (m.width + 8))
        val from = (size.width - cell * m.width) / 2
        for (y in 0 until m.height) for (x in 0 until m.width) {
            if (m.get(x, y).toInt() == 1) drawRect(Color.Black, Offset(from + x * cell, from + y * cell), Size(cell, cell))
        }
    }
}
