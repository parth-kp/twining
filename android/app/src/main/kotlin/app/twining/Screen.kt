package app.twining

import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

class Actions(val scan: () -> Unit, val pause: () -> Unit, val send: () -> Unit, val files: () -> Unit, val folder: () -> Unit, val downloads: () -> Unit, val auto: () -> Unit, val check: () -> Unit, val update: () -> Unit, val cancel: () -> Unit, val unpair: () -> Unit, val tile: (() -> Unit)?, val closeTip: () -> Unit)

/** [folder] is null for Downloads. [ready] is a version waiting to be installed. */
class Choices(val folder: String?, val autoUpdate: Boolean, val ready: String?, val status: String?, val tip: Tip?)

private class Palette(val bg: Color, val card: Color, val ink: Color, val soft: Color, val line: Color, val mac: Color, val phone: Color, val button: Color, val onButton: Color)

private val Light = Palette(Color(0xFFF5F6FD), Color.White, Color(0xFF10143A), Color(0xFF555A7C), Color(0x1F10143A), Color(0xFF2746E8), Color(0xFFF0522B), Color(0xFF2746E8), Color.White)
private val Dark = Palette(Color(0xFF13173A), Color(0xFF2A2F58), Color(0xFFF1F3FF), Color(0xFFAAB0D6), Color(0x24FFFFFF), Color(0xFF8EA2FF), Color(0xFFFF8A68), Color(0xFFAAB8FF), Color(0xFF0C1030))
private val Colors = staticCompositionLocalOf { Light }

@Composable
fun Screen(state: State, busy: Boolean, set: Choices, act: Actions) {
    var settings by rememberSaveable { mutableStateOf(false) }
    BackHandler(settings) { settings = false }
    CompositionLocalProvider(Colors provides if (isSystemInDarkTheme()) Dark else Light) {
        val c = Colors.current
        Column(
            Modifier.fillMaxSize().background(c.bg).safeDrawingPadding().padding(horizontal = 24.dp).padding(top = 20.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).widthIn(max = 480.dp), verticalAlignment = Alignment.CenterVertically) {
                if (settings) RoundButton(BACK, "Back") { settings = false }
                Label(if (settings) "Settings" else "Twining", 28, FontWeight.Bold, Modifier.weight(1f).padding(start = if (settings) 8.dp else 0.dp), spacing = -0.02f)
                if (state.status == Status.CONNECTED && !settings) RoundButton(if (state.paused) PLAY else PAUSE, if (state.paused) "Resume sharing" else "Pause sharing", act.pause)
                if (!settings) RoundButton(SLIDERS, "Settings") { settings = true }
            }
            if (settings) Settings(state, set, act) { settings = false }
            else if (state.status == Status.UNPAIRED) Unpaired(state, busy, act) else Paired(state, set, act)
        }
    }
}

@Composable
private fun ColumnScope.Unpaired(state: State, busy: Boolean, act: Actions) {
    Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Strands(twined = false, apart = true, moving = null, pulse = null)
        Spacer(Modifier.height(24.dp))
        Label("Pair with your computer", 22, FontWeight.SemiBold, align = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Label(state.notice ?: "Open Twining on your computer, then scan the code. Both need to be on the same Wi-Fi.", 16, color = Colors.current.soft, align = TextAlign.Center, live = true)
    }
    BigButton(if (busy) "Pairing…" else "Scan code", !busy, act.scan)
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun ColumnScope.Paired(state: State, set: Choices, act: Actions) {
    val c = Colors.current
    val on = state.status == Status.CONNECTED
    Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(20.dp))
        Strands(on && !state.paused, !on, state.moving, state.last)
        Row(Modifier.fillMaxWidth()) {
            Label(state.macName, 14, FontWeight.Medium, Modifier.weight(1f), lines = 1)
            Label("Phone", 14, FontWeight.Medium)
        }
        Spacer(Modifier.height(16.dp))
        Label(if (!on) "Can't find your computer" else if (state.paused) "Paused" else "Connected", 18, FontWeight.SemiBold, Modifier.fillMaxWidth(), align = TextAlign.Center, live = true)
        val hint = state.notice ?: when {
            !on -> "Check both are on the same Wi-Fi. Twining reconnects by itself."
            state.paused -> "Nothing is being shared."
            else -> null
        }
        if (hint != null) Label(hint, 15, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), color = c.soft, align = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        if (state.moving != null) MovingCard(state.moving, act.cancel) else if (state.last != null) LastCard(state.last)
        if (on && set.tip != null) {
            Spacer(Modifier.height(10.dp))
            TipCard(set.tip, act)
        }
    }
    val ready = on && !state.paused
    BigButton("Send files", ready, act.files)
    Spacer(Modifier.height(10.dp))
    BigButton("Send clipboard", ready, act.send, quiet = true)
    if (set.ready != null) TextButton("Update to version ${set.ready}", c.mac, act.update) else Spacer(Modifier.height(12.dp))
}

@Composable
private fun ColumnScope.Settings(state: State, set: Choices, act: Actions, close: () -> Unit) {
    val c = Colors.current
    Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(20.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(horizontal = 16.dp)) {
            Setting("Save files to", set.folder ?: "Downloads", "Change", act.folder)
            if (set.folder != null) Setting("Go back to Downloads", null, "Reset", act.downloads)
            if (act.tile != null) Setting("Quick Settings tile", "Send your clipboard from any app", "Add", act.tile)
            Setting("Update automatically", null, if (set.autoUpdate) "On" else "Off", act.auto)
            if (set.ready != null) Setting("Version ${BuildConfig.VERSION_NAME}", set.status, "Update", act.update) else Setting("Version ${BuildConfig.VERSION_NAME}", set.status, "Check", act.check)
        }
        Spacer(Modifier.height(12.dp))
        Label("Photos you copy on your computer are also kept in Pictures.", 14, color = c.soft, modifier = Modifier.padding(horizontal = 16.dp))
    }
    if (state.status != Status.UNPAIRED) {
        var sure by remember { mutableStateOf(false) }
        LaunchedEffect(sure) { if (sure) { delay(3000); sure = false } }
        TextButton(if (sure) "Tap again to unpair" else "Unpair ${state.macName}", c.phone) { if (sure) { act.unpair(); close() } else sure = true }
    }
}

@Composable
private fun Setting(title: String, detail: String?, action: String, onClick: () -> Unit) {
    val c = Colors.current
    Row(Modifier.fillMaxWidth().press(onClick = onClick).heightIn(min = 64.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Label(title, 16, FontWeight.Medium)
            if (detail != null) Label(detail, 14, color = c.soft)
        }
        Label(action, 15, FontWeight.SemiBold, color = c.mac)
    }
}

@Composable
private fun Card(icon: String, title: String, detail: String, progress: Float? = null, end: @Composable () -> Unit) {
    val c = Colors.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(c.line), Alignment.Center) { Glyph(icon, c.mac, 24) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Label(title, 16, FontWeight.Medium, lines = 1)
            Label(detail, 14, color = c.soft)
            if (progress != null) Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(5.dp).clip(CircleShape).background(c.line)) {
                Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(c.phone))
            }
        }
        end()
    }
}

@Composable
private fun LastCard(item: Item) {
    val now by produceState(System.currentTimeMillis(), item) { while (true) { value = System.currentTimeMillis(); delay(30_000) } }
    val ago = if (now - item.at < 60_000) "just now" else DateUtils.getRelativeTimeSpanString(item.at, now, DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
    val size = if (item.kind == "text") "" else Formatter.formatShortFileSize(LocalContext.current, item.size) + " · "
    Card(icon(item.kind), item.name, "$size${if (item.outgoing) "Sent" else "Received"} $ago") { Glyph(OK, Colors.current.mac, 24) }
}

@Composable
private fun TipCard(tip: Tip, act: Actions) {
    val add = if (tip == Tip.ADD_TILE) act.tile else null
    val c = Colors.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label(if (tip == Tip.ADD_TILE) "Send with one tap" else "Even quicker next time", 16, FontWeight.Medium, Modifier.weight(1f))
            RoundButton(CLOSE, "Close tip", act.closeTip)
        }
        val text = when {
            tip == Tip.USE_TILE -> "Swipe down from the top of the screen and tap the Twining tile. It sends what you copied, from any app."
            add != null -> "Add Twining to Quick Settings to send what you copied from any app."
            else -> "Add Twining to Quick Settings to send what you copied from any app. Swipe down twice, tap the pencil and drag Twining up."
        }
        Label(text, 14, color = c.soft, modifier = Modifier.padding(end = 8.dp, bottom = if (add != null) 0.dp else 12.dp))
        if (add != null) Box(Modifier.press(onClick = add).heightIn(min = 48.dp).padding(end = 16.dp), Alignment.CenterStart) { Label("Add to Quick Settings", 15, FontWeight.SemiBold, color = c.mac) }
    }
}

@Composable
private fun MovingCard(m: Moving, cancel: () -> Unit) {
    val ctx = LocalContext.current
    fun size(n: Long) = Formatter.formatShortFileSize(ctx, n)
    val rate = if (m.rate > 0) ", ${size(m.rate.toLong())}/s" else ""
    Card(FILE, m.name, "${size(m.done)} of ${size(m.total)}$rate", m.done.toFloat() / m.total) { RoundButton(CLOSE, "Cancel transfer", cancel) }
}

/** The signature: twined when connected, relaxed when paused, broken when the other device is missing. */
@Composable
private fun Strands(twined: Boolean, apart: Boolean, moving: Moving?, pulse: Item?) {
    val c = Colors.current
    val calm = Settings.Global.getFloat(LocalContext.current.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    val settle = if (calm) snap() else spring<Float>(Spring.DampingRatioNoBouncy, 130f)
    val twist by animateFloatAsState(if (twined) 1f else 0f, settle)
    val gap by animateFloatAsState(if (apart) 1f else 0f, settle)
    val bead = remember { Animatable(-1f) }
    var seen by remember { mutableStateOf(pulse) }
    LaunchedEffect(pulse) {
        if (pulse == null || pulse == seen) return@LaunchedEffect
        seen = pulse
        bead.snapTo(-1f)
        if (calm || pulse.kind == "file") return@LaunchedEffect
        bead.snapTo(if (pulse.outgoing) 1f else 0f)
        bead.animateTo(if (pulse.outgoing) 0f else 1f, spring(Spring.DampingRatioNoBouncy, 70f))
        bead.snapTo(-1f)
    }
    val at = moving?.let { val p = it.done.toFloat() / it.total; if (it.outgoing) 1 - p else p } ?: bead.value.takeIf { it >= 0f }
    Canvas(Modifier.fillMaxWidth().height(104.dp).semantics { contentDescription = "" }) {
        val inset = 6.dp.toPx()
        strands(inset, size.width - inset, size.height / 2, 24.dp.toPx(), 5.dp.toPx(), twist, gap, c.mac, c.phone)
        if (at != null) {
            val p = Offset(inset + (size.width - 2 * inset) * at, size.height / 2)
            drawCircle(c.bg, 14.dp.toPx(), p)
            drawCircle(c.phone, 11.dp.toPx(), p)
        }
    }
}

private fun DrawScope.strands(x0: Float, x1: Float, y: Float, amp: Float, width: Float, k: Float, gap: Float, a: Color, b: Color) {
    val turns = 4
    fun draw(color: Color, sign: Int, from: Float, to: Float) {
        val path = Path()
        for (i in 0..60) {
            val t = from + (to - from) * i / 60
            val o = sign * amp * (k * sin(turns * PI * t) + (1 - k) * .55 * sin(PI * t)).toFloat()
            val x = x0 + (x1 - x0) * t
            if (i == 0) path.moveTo(x, y + o) else path.lineTo(x, y + o)
        }
        drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    val cut = .5f - .16f * gap
    for ((color, sign) in listOf(a to 1, b to -1)) {
        if (gap > .02f) { draw(color, sign, 0f, cut); draw(color, sign, 1 - cut, 1f) } else draw(color, sign, 0f, 1f)
    }
    if (k > .5f && gap < .02f) for (i in 1 until turns step 2) draw(a, 1, (i - .3f) / turns, (i + .3f) / turns)
}

@Composable
private fun Label(
    text: String, size: Int, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier, color: Color = Colors.current.ink,
    align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE, spacing: Float = 0f, live: Boolean = false,
) = BasicText(
    text, if (live) modifier.semantics { liveRegion = LiveRegionMode.Polite } else modifier,
    TextStyle(color, size.sp, weight, textAlign = align, lineHeight = (size * if (size > 20) 1.15 else 1.4).sp, letterSpacing = (size * spacing).sp),
    maxLines = lines, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun Modifier.press(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) .97f else 1f, spring(Spring.DampingRatioNoBouncy, 900f))
    return scale(s).clickable(source, null, enabled, role = Role.Button, onClick = onClick)
}

@Composable
private fun BigButton(label: String, enabled: Boolean, onClick: () -> Unit, quiet: Boolean = false) {
    val c = Colors.current
    Box(
        Modifier.widthIn(max = 480.dp).fillMaxWidth().alpha(if (enabled) 1f else .45f).press(enabled, onClick).clip(CircleShape).background(if (quiet) c.line else c.button).heightIn(min = 60.dp).padding(12.dp),
        Alignment.Center,
    ) { Label(label, 18, FontWeight.SemiBold, color = if (quiet) c.ink else c.onButton) }
}

@Composable
private fun TextButton(label: String, color: Color, onClick: () -> Unit) =
    Box(Modifier.press(onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 12.dp), Alignment.Center) { Label(label, 15, FontWeight.SemiBold, color = color) }

@Composable
private fun RoundButton(icon: String, label: String, onClick: () -> Unit) =
    Box(Modifier.size(48.dp).press(onClick = onClick).semantics { contentDescription = label }, Alignment.Center) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Colors.current.line), Alignment.Center) { Glyph(icon, Colors.current.ink, 20) }
    }

@Composable
private fun Glyph(data: String, color: Color, size: Int) {
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    Canvas(Modifier.size(size.dp)) {
        val f = this.size.width / 24
        drawContext.canvas.save()
        drawContext.canvas.scale(f, f)
        drawPath(path, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawContext.canvas.restore()
    }
}

private fun icon(kind: String) = when (kind) { "text" -> TEXT; "image" -> IMAGE; else -> FILE }
private const val TEXT = "M5 6h14M12 6v13M9 19h6"
private const val IMAGE = "M4 5h16v14H4zM4 16l5-5 4 4 3-3 4 4M15 9h.01"
private const val FILE = "M7 3h7l4 4v14H7zM14 3v4h4"
private const val PAUSE = "M9 6v12M15 6v12"
private const val PLAY = "M8 5l11 7-11 7z"
private const val OK = "M5 12l5 5 9-10"
private const val CLOSE = "M7 7l10 10M17 7L7 17"
private const val BACK = "M15 5l-7 7 7 7"
private const val SLIDERS = "M4 8h9M19 8h1M4 16h1M11 16h9M16 5a3 3 0 1 0 0 6a3 3 0 1 0 0-6M8 13a3 3 0 1 0 0 6a3 3 0 1 0 0-6"
