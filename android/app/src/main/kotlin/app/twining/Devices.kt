package app.twining

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.twining.core.Me
import kotlinx.coroutines.delay

internal const val ME = "me"
internal val Me.kind get() = if (icon == "tablet") "tablet" else "phone"
private val Device.status get() = if (!connected) "Away" else if (paused) "Paused" else "Connected"

private val icons = linkedMapOf(
    "laptop" to "M5 6h14v9H5zM3 18h18",
    "desktop" to "M4 4h16v11H4zM12 15v4M8 19h8",
    "phone" to "M8.5 3h7A1.5 1.5 0 0 1 17 4.5v15a1.5 1.5 0 0 1-1.5 1.5h-7A1.5 1.5 0 0 1 7 19.5v-15A1.5 1.5 0 0 1 8.5 3zM11 18h2",
    "tablet" to "M4.5 5h15A1.5 1.5 0 0 1 21 6.5v11a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5v-11A1.5 1.5 0 0 1 4.5 5zM11 16h2",
    "home" to "M4 11l8-7 8 7M6 9.5V20h12V9.5M10 20v-6h4v6",
    "work" to "M4 8h16v11H4zM9 8V5h6v3M4 13h16",
    "game" to "M8 7h8a5 5 0 0 1 5 5v2.5a2.5 2.5 0 0 1-4.6 1.4L15 14H9l-1.4 1.9A2.5 2.5 0 0 1 3 14.5V12a5 5 0 0 1 5-5zM8 9.5v3M6.5 11h3M16 11h.01",
    "music" to "M9 18V6l11-2v12M9 18a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0M20 16a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0",
    "heart" to "M12 20s-8-4.6-8-10.4A4.4 4.4 0 0 1 12 7a4.4 4.4 0 0 1 8 2.6C20 15.4 12 20 12 20z",
    "star" to "M12 3.5l2.6 5.4 5.9.8-4.3 4.1 1 5.9-5.2-2.8-5.2 2.8 1-5.9L3.5 9.7l5.9-.8z",
    "leaf" to "M5 19C4 10 10 4 20 4c0 10-6 16-13 14M5 20c2-6 6-9 10-11",
    "bolt" to "M13 3L5 14h6l-1 7 8-11h-6z",
)

@Composable
internal fun DeviceRow(d: Device, onClick: () -> Unit) = DeviceRow(d.icon, d.name, d.status, d.ready, onClick)

@Composable
internal fun DeviceRow(icon: String, name: String, detail: String, lit: Boolean = true, onClick: () -> Unit) {
    val c = Colors.current
    Row(Modifier.fillMaxWidth().press(onClick = onClick).heightIn(min = 60.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        DeviceIcon(icon, lit)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Label(name, 16, FontWeight.Medium, lines = 1)
            Label(detail, 14, color = c.soft)
        }
        Glyph(MORE, c.soft, 18)
    }
}

@Composable
private fun DeviceIcon(icon: String, lit: Boolean) {
    val c = Colors.current
    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(c.line), Alignment.Center) { Glyph(icons[icon] ?: icons.getValue("laptop"), if (lit) c.mac else c.soft, 22) }
}

@Composable
internal fun AddRow(label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Colors.current
    Row(Modifier.fillMaxWidth().press(enabled, onClick).heightIn(min = 60.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp), Alignment.Center) { Glyph(PLUS, c.mac, 22) }
        Label(label, 16, FontWeight.SemiBold, Modifier.padding(start = 14.dp), color = c.mac)
    }
}

/** [device] is null for this phone. */
@Composable
internal fun ColumnScope.DevicePage(device: Device?, state: State, act: Actions) {
    val c = Colors.current
    val shown = device?.name ?: state.me.name
    val icon = device?.icon ?: state.me.icon
    val save by rememberUpdatedState { s: String -> if (device == null) act.rename(s, null) else act.label(device.id, s, null) }
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    val commit by rememberUpdatedState { typed?.let { if (it != saved) { saved = it; save(it) } } }
    LaunchedEffect(typed) { delay(700); commit() }
    DisposableEffect(Unit) { onDispose { commit() } }
    Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(20.dp))
        val focus = LocalFocusManager.current
        Label("Name", 15, FontWeight.SemiBold, Modifier.padding(start = 16.dp, bottom = 8.dp), color = c.soft)
        BasicTextField(
            typed ?: shown, { typed = it.replace("\n", "").take(63) },
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).heightIn(min = 56.dp).padding(16.dp).semantics { contentDescription = "Name" },
            textStyle = TextStyle(c.ink, 17.sp, FontWeight.Medium), singleLine = true, cursorBrush = SolidColor(c.mac),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        )
        Spacer(Modifier.height(20.dp))
        Label("Icon", 15, FontWeight.SemiBold, Modifier.padding(start = 16.dp, bottom = 8.dp), color = c.soft)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(10.dp)) {
            for (row in icons.entries.chunked(4)) Row {
                for ((id, path) in row) {
                    val on = id == icon
                    Box(
                        Modifier.weight(1f).padding(4.dp).heightIn(min = 60.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.button else c.card)
                            .selectable(on, role = Role.RadioButton) { if (device == null) act.rename(null, id) else act.label(device.id, null, id) }
                            .semantics { contentDescription = id },
                        Alignment.Center,
                    ) { Glyph(path, if (on) c.onButton else c.ink, 26) }
                }
            }
        }
        Label(if (device == null) "Your other devices see this name and icon." else "Only changes how it looks on this ${state.me.kind}.", 14, color = c.soft, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
    }
    if (device != null) {
        var sure by remember { mutableStateOf(false) }
        LaunchedEffect(sure) { if (sure) { delay(3000); sure = false } }
        TextButton(if (sure) "Tap again to unpair" else "Unpair ${device.name}", c.phone) { if (sure) act.unpair(device.id) else sure = true }
    }
}

/** Asks which computers a file goes to. Nothing is sent until Send is tapped. */
@Composable
fun SendTo(file: String, devices: List<Device>, last: Set<String>, close: () -> Unit, send: (Set<String>) -> Unit) {
    var ticked by rememberSaveable { mutableStateOf(devices.filter { it.id in last && it.ready }.map { it.id }) }
    val ready = devices.filter { it.ready && it.id in ticked }.map { it.id }.toSet()
    val rise = remember { Animatable(1f) }
    LaunchedEffect(Unit) { rise.animateTo(0f, spring(Spring.DampingRatioNoBouncy, 500f)) }
    BackHandler(onBack = close)
    Themed {
        val c = Colors.current
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { alpha = 1 - rise.value }.background(Color(0x80000000))
                    .clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Close", onClick = close).semantics { contentDescription = "Close" },
            )
            Column(
                Modifier.align(Alignment.BottomCenter).statusBarsPadding().padding(top = 24.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .graphicsLayer { translationY = size.height * rise.value }
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(c.bg)
                    .pointerInput(Unit) { detectTapGestures {} }.navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Label("Send to", 24, FontWeight.Bold, Modifier.semantics { heading() }, spacing = -0.02f)
                        Label(file, 15, color = c.soft, lines = 1)
                    }
                    RoundButton(CLOSE, "Don't send", close)
                }
                Spacer(Modifier.height(16.dp))
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Group {
                        for (d in devices) {
                            val on = d.id in ready
                            Row(
                                Modifier.fillMaxWidth().alpha(if (d.ready) 1f else .5f)
                                    .toggleable(on, enabled = d.ready, role = Role.Checkbox) { ticked = if (it) ticked + d.id else ticked - d.id }
                                    .heightIn(min = 64.dp).padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                DeviceIcon(d.icon, d.ready)
                                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                    Label(d.name, 16, FontWeight.Medium, lines = 1)
                                    if (!d.ready) Label(if (d.connected) "Paused" else "Away", 14, color = c.soft)
                                }
                                Box(
                                    Modifier.size(26.dp).clip(CircleShape).then(if (on) Modifier.background(c.button) else Modifier.border(2.dp, c.soft, CircleShape)),
                                    Alignment.Center,
                                ) { if (on) Glyph(OK, c.onButton, 16) }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                BigButton(if (ready.size > 1) "Send to ${ready.size} devices" else "Send", ready.isNotEmpty(), { send(ready) })
            }
        }
    }
}

private const val MORE = "M9 5l7 7-7 7"
private const val PLUS = "M12 5v14M5 12h14"
