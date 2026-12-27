package app.twining

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.SoundPool
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.*

private const val PI_F = PI.toFloat()
private const val LENGTH = 10f
private fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
private fun ease(x: Float): Float { val k = x.coerceIn(0f, 1f); return k * k * (3 - 2 * k) }
private fun out(x: Float) = 1 - (1 - x.coerceIn(0f, 1f)).pow(3)
private fun keys(t: Float, vararg k: Float): Float {
    if (t <= k[0]) return k[1]
    for (i in 2 until k.size step 2) if (t < k[i]) return mix(k[i - 1], k[i + 1], ease((t - k[i - 2]) / (k[i] - k[i - 2])))
    return k.last()
}

/** How the threads, devices and sky look at one moment. */
private class Pose(var left: Float = 1f, var right: Float = 1f, var twist: Float = 1f, var amp: Float = .1f, var devices: Float = 0f, var day: Float = 1f, var frame: Float = 0f) {
    fun moveTo(g: Pose, dt: Float) {
        val k = 1 - exp(-dt * 2.6f)
        left = 1f; right = 1f
        twist = mix(twist, g.twist, k); amp = mix(amp, g.amp, k); devices = mix(devices, g.devices, k); day = mix(day, g.day, k); frame = mix(frame, g.frame, k)
    }
}

private fun film(t: Float) = Pose(
    left = keys(t, 0f, 0f, 1.1f, .36f, 1.95f, .6f, 2.35f, .36f, 2.5f, .36f, 3f, 1f),
    right = keys(t, .6f, 0f, 1.4f, .34f, 1.95f, .6f, 2.35f, .36f, 2.5f, .36f, 3f, 1f),
    twist = keys(t, 2.7f, 0f, 3.1f, 1f),
    amp = keys(t, 2.7f, .17f, 3.1f, .12f, 4f, .12f, 4.7f, .055f, 8.6f, .055f, 9f, .022f, 9.4f, .022f, 10f, .1f),
    devices = keys(t, 4f, 0f, 4.8f, 1f, 9.3f, 1f, 9.75f, 0f),
    day = keys(t, 0f, 0f, 2.8f, .12f, 3.15f, 1f),
)

private enum class Kind { TEXT, IMAGE, FILE }
private class Cue(val from: Float, val to: Float, val text: String)
private class Load(val from: Float, val to: Float, val toPhone: Boolean, val kind: Kind)

private val cues = listOf(Cue(.25f, 1.75f, "Your computer. Your phone."), Cue(1.85f, 2.85f, "So close."), Cue(3.05f, 4.35f, "Twining"), Cue(4.55f, 6.4f, "Copy here. Paste there."), Cue(6.6f, 8.55f, "Photos and files too."), Cue(8.7f, 9.9f, "No server. No account."))
private val loads = listOf(Load(4.9f, 5.7f, true, Kind.TEXT), Load(6.8f, 7.55f, false, Kind.IMAGE), Load(7.8f, 8.6f, true, Kind.FILE))

class Show(context: Context) {
    enum class Phase { FILM, PAIR, JOIN, DONE }

    private val calm = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    val sound = Sound(context)
    var phase by mutableStateOf(Phase.FILM)
        private set
    internal var t = 0f
    internal var since = 0f
    internal var clock = 0f
    internal var flash = -9f
    private var pose = film(0f)
    private var item: Item? = null
    private var sentAt = -9f
    private val plucks = ArrayDeque<Pair<Float, Float>>()

    init { if (calm) skip() else sound.film() }

    fun skip() {
        if (phase != Phase.FILM) return
        sound.stopFilm()
        pose = film(LENGTH)
        enter(Phase.PAIR)
    }

    private fun enter(p: Phase) {
        phase = p
        since = 0f
        if (p == Phase.JOIN) { sound.play("bloom"); flash = clock + .35f }
    }

    fun step(dt: Float, state: State) {
        clock += dt
        since += dt
        while (plucks.isNotEmpty() && clock - plucks.first().first > 2) plucks.removeFirst()
        val go = if (calm) 9f else dt
        when (phase) {
            Phase.FILM -> {
                if (t < 3 && t + dt >= 3) flash = clock
                t += dt
                pose = film(t)
                if (t >= LENGTH) enter(Phase.PAIR)
            }
            Phase.PAIR -> { pose.moveTo(Pose(frame = 1f, amp = .06f), go); if (state.status == Status.CONNECTED) enter(Phase.JOIN) }
            Phase.JOIN -> { pose.moveTo(Pose(amp = .13f), go); if (since > 2.4f) { item = state.last; enter(Phase.DONE) } }
            Phase.DONE -> {
                pose.moveTo(Pose(amp = .055f, devices = 1f), go)
                if (state.last != item) { item = state.last; sentAt = clock; sound.play("ding") }
            }
        }
    }

    private fun load(): Pair<Float, Kind>? {
        if (phase == Phase.FILM) return loads.firstOrNull { t in it.from..it.to }?.let { val p = ease((t - it.from) / (it.to - it.from)); (if (it.toPhone) p else 1 - p) to it.kind }
        val i = item ?: return null
        if (calm || clock - sentAt >= 1) return null
        val p = ease(clock - sentAt)
        return (if (i.outgoing) 1 - p else p) to when (i.kind) { "text" -> Kind.TEXT; "image" -> Kind.IMAGE; else -> Kind.FILE }
    }

    internal class Words(val title: String, val detail: String?, val age: Float, val fade: Float)

    internal fun words(state: State) = when (phase) {
        Phase.FILM -> cues.firstOrNull { t in it.from..it.to }?.let { Words(it.text, null, t - it.from, ease((it.to - t) / .22f)) }
        Phase.PAIR -> Words("Now, yours.", state.notice ?: "Open Twining on your computer, then scan the code it shows.", since - .4f, 1f)
        Phase.JOIN -> Words("Connected.", "${state.names} and your ${if (state.me.icon == "tablet") "tablet" else "phone"} are tied together.", since, 1f)
        Phase.DONE -> Words("Try it.", if (sentAt < 0) if (state.devices.any { it.icon == "phone" || it.icon == "tablet" }) "Copy anything on the other one, tap Send clipboard there, then paste it here." else "Copy anything on your computer, then paste it here." else "That’s all there is to it.", since, 1f)
    }

    fun drag(from: Offset, to: Offset, size: Size) {
        if (calm || pose.twist < .8f || phase == Phase.DONE) return
        val (a, b) = ends(pose, size)
        val y = a.y + (b.y - a.y) * .5f
        if ((from.y - y) * (to.y - y) >= 0) return
        val u = ((to.x - a.x) / (b.x - a.x)).coerceIn(.04f, .96f)
        plucks.addLast(clock to u)
        if (plucks.size > 5) plucks.removeFirst()
        sound.play("pluck${(u * 5).toInt().coerceAtMost(4)}")
    }

    // Everything below is drawn in dp.

    private class Layout(val mw: Float, val mx: Float, val my: Float, val ph: Float, val px: Float, val py: Float, val tall: Boolean)

    private fun layout(s: Size) = if (s.height > s.width * 1.05f) Layout(min(s.width * .68f, s.height * .36f), s.width * .5f, s.height * .37f, s.height * .215f, s.width * .5f, s.height * .725f, true)
    else Layout(min(s.width * .33f, s.height * .62f), s.width * .24f, s.height * .6f, min(s.height * .47f, s.width * .34f), s.width * .8f, s.height * .6f, false)

    private fun ends(p: Pose, s: Size): Pair<Offset, Offset> {
        val l = layout(s)
        val y = s.height * if (l.tall) .5f else .58f
        val a = if (l.tall) Offset(l.mx, l.my + l.mw * .32f + 8) else Offset(l.mx + l.mw / 2 + 4, l.my)
        val b = if (l.tall) Offset(l.px, l.py - l.ph / 2 - 2) else Offset(l.px - l.ph * .245f, l.py)
        return Offset(mix(-s.width * .04f, a.x, p.devices), mix(y, a.y, p.devices)) to Offset(mix(s.width * 1.04f, b.x, p.devices), mix(y, b.y, p.devices))
    }

    internal fun draw(d: DrawScope, s: Size) = with(d) {
        sky(s)
        val load = load()
        rope(s, load?.first)
        devices(s)
        if (load != null) {
            val (a, b) = ends(pose, s)
            val u = load.first
            icon(load.second, mix(a.x, b.x, u), mix(a.y, b.y, u), 36 * (min(u, 1 - u) * 9).coerceIn(.3f, 1f), 1f)
        }
        finder(s)
    }

    private fun DrawScope.sky(s: Size) {
        val p = pose
        val big = max(s.width, s.height)
        val mid = Offset(s.width / 2, s.height * if (layout(s).tall) .5f else .58f)
        drawRect(lerp(Color(0xFF0A0F45), Color(0xFF2746E8), p.day), size = s)
        fun pool(c: Color, at: Offset, r: Float) = drawRect(Brush.radialGradient(listOf(c, c.copy(alpha = 0f)), at, r), size = s)
        pool(lerp(Color(0xFF2746E8), Color(0xFF5B78FF), p.day).copy(alpha = .55f * (p.left * 3).coerceIn(0f, 1f)), Offset(0f, s.height * .9f), big * .75f)
        pool(lerp(Color(0xFFF0522B), Coral, p.day).copy(alpha = .3f * (p.right * 3).coerceIn(0f, 1f)), Offset(s.width, s.height * .1f), big * .6f)
        val f = clock - flash
        for (i in 0 until 70) {
            val r = .5f + i % 5 * .35f
            var x = frac(sin(i * 12.9898) * 43758.5453 + clock * .004 * r) * s.width
            var y = frac(sin(i * 78.233) * 24634.6345 - clock * .003 * r) * s.height
            if (f in 0f..3f) {
                val e = out(f / 2) * (1 - f / 3) * 90 / r
                val h = max(1f, hypot(x - mid.x, y - mid.y))
                x += (x - mid.x) / h * e; y += (y - mid.y) / h * e
            }
            drawCircle(if (i % 4 == 1) Color(0xFFFFB49C) else Color.White, r, Offset(x, y), alpha = .16f + .12f * (i % 4))
        }
        if (f < 1.8f) for (delay in floatArrayOf(0f, .18f)) if (f > delay) {
            val e = out((f - delay) / 1.6f)
            drawCircle(Color.White, e * big * .55f, mid, alpha = (1 - e) * .5f, style = Stroke(mix(16f, 1f, e)))
        }
    }

    private fun DrawScope.rope(s: Size, load: Float?) {
        val p = pose
        val tall = layout(s).tall
        val (a, b) = ends(p, s)
        val dir = b - a
        val len = dir.getDistance()
        val n = Offset(-dir.y / len, dir.x / len)
        val amp = p.amp * min(s.height, s.width * .9f)
        val turns = if (p.devices > .5f) (if (tall) 2 else 4) else if (tall) 4 else 6
        val wide = min(s.width, s.height * 1.6f)
        val width = mix(max(6f, wide * .0125f), max(4.5f, wide * .008f), p.devices)
        var depth = 0f
        fun at(k: Int, u: Float): Offset {
            val ph = turns * PI_F * u + k * PI_F + clock * .55f
            val w = clock * .8f
            var o = p.twist * amp * sin(ph) * ease(min(u, 1 - u) * 7)
            o += (1 - p.twist) * amp * ((if (k == 1) .38f else -.38f) + .55f * sin(u * 5 + w + k * 2) + .25f * sin(u * 11 - w * 1.3f))
            if (load != null) { val d = (u - load) * len / 46; val q = sin(ph); o += q / (abs(q) + .22f) * (if (tall) 20 else 30) * exp(-d * d) * p.twist }
            for ((t0, u0) in plucks) { val e = clock - t0; o += 18 * exp(-e * 3.2f) * sin(e * 48) * if (u < u0) u / u0 else (1 - u) / (1 - u0) }
            depth = cos(ph) * p.twist + (if (k == 1) -.2f else .2f) * (1 - p.twist)
            return a + dir * u + n * o
        }
        val back = ArrayList<Pair<Int, Path>>()
        val front = ArrayList<Pair<Int, Path>>()
        for (k in 0..1) {
            val h = if (k == 1) p.right else p.left
            if (h < .004f) continue
            var path = Path()
            var up: Boolean? = null
            for (i in 0..120) {
                val u = i / 120f * h
                val q = at(k, if (k == 1) 1 - u else u)
                val z = depth >= 0
                if (up == null) { path.moveTo(q.x, q.y); up = z } else {
                    path.lineTo(q.x, q.y)
                    if (z != up) { (if (up) front else back) += k to path; path = Path().apply { moveTo(q.x, q.y) }; up = z }
                }
            }
            (if (up == true) front else back) += k to path
            if (h < .995f) {
                val q = at(k, if (k == 1) 1 - h else h)
                val c = if (k == 1) Coral else Color(0xFFB9C6FF)
                drawCircle(Brush.radialGradient(listOf(c.copy(alpha = .56f), c.copy(alpha = 0f)), q, width * 6), width * 6, q)
            }
        }
        val colors = listOf(lerp(Color(0xFF9DB0FF), Color.White, p.day), Coral)
        val stroke = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val canvas = drawContext.canvas
        canvas.saveLayer(Rect(Offset.Zero, s), androidx.compose.ui.graphics.Paint().apply { alpha = 1 - p.frame * .65f })
        for ((k, path) in back) {
            drawPath(path, colors[k], style = stroke)
            drawPath(path, Color(0xFF0A1466), .28f * p.twist, stroke)
        }
        for ((k, path) in front) {
            drawPath(path, colors[k], style = stroke)
            translate(0f, -width * .22f) { drawPath(path, Color.White, .5f, Stroke(width * .2f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
        }
        canvas.restore()
    }

    private fun DrawScope.box(c: Color, x: Float, y: Float, w: Float, h: Float, r: Float, o: Float) = drawRoundRect(c, Offset(x, y), Size(w, h), CornerRadius(r), alpha = o)

    private fun DrawScope.photo(x: Float, y: Float, w: Float, h: Float, r: Float, o: Float) = clipPath(Path().apply { addRoundRect(RoundRect(Rect(x, y, x + w, y + h), CornerRadius(r))) }) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFFFFB27A), Color(0xFFFFE3C2)), y, y + h), Offset(x, y), Size(w, h), o)
        drawCircle(Color(0xFFFFF6E6), h * .13f, Offset(x + w * .68f, y + h * .38f), o)
        drawPath(Path().apply { moveTo(x, y + h * .72f); quadraticTo(x + w * .3f, y + h * .3f, x + w * .62f, y + h * .74f); lineTo(x + w, y + h); lineTo(x, y + h) }, Color(0xFF4A62D8), o)
        drawPath(Path().apply { moveTo(x + w * .25f, y + h); quadraticTo(x + w * .72f, y + h * .42f, x + w * 1.1f, y + h * .9f); lineTo(x + w, y + h) }, Color(0xFF2238A8), o)
    }

    private fun DrawScope.icon(kind: Kind, x: Float, y: Float, z: Float, o: Float) {
        if (kind == Kind.IMAGE) return photo(x - z * .62f, y - z * .47f, z * 1.24f, z * .94f, z * .14f, o)
        box(if (kind == Kind.FILE) Coral else Color.White, x - z * .42f, y - z / 2, z * .84f, z, z * .14f, o)
        for ((dy, l) in listOf(-.2f to .5f, 0f to .5f, .2f to .3f)) box(if (kind == Kind.FILE) Color.White else Color(0xFF2746E8), x - z * .25f, y + z * (dy - .0375f), z * l, z * .075f, 0f, o)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private fun DrawScope.text(v: String, size: Float, c: Color, x: Float, y: Float, o: Float) {
        paint.textSize = size
        paint.typeface = medium
        paint.color = c.copy(alpha = o).toArgb()
        drawContext.canvas.nativeCanvas.drawText(v, x, y, paint)
    }

    private fun DrawScope.devices(s: Size) {
        val o = ease(pose.devices * 1.6f - .6f)
        if (o <= 0) return
        val now = if (phase == Phase.FILM) t else 99f
        val ink = Color(0xFF10143A)
        translate(0f, (1 - o) * 30) {
            val l = layout(s)
            val mh = l.mw * .64f; val x = l.mx - l.mw / 2; val y = l.my - mh / 2; val u = l.mw / 100
            drawOval(Color(0xFF02062E), Offset(l.mx - l.mw * .6f, y + mh + u * 1.8f), Size(l.mw * 1.2f, u * 6.4f), alpha = .33f * o)
            box(Color(0xFF0B0D1C), x, y, l.mw, mh, u * 4, o)
            drawRoundRect(Brush.linearGradient(listOf(Color(0xFFC9D3FF), Color(0xFF8FA3FF)), Offset(x, y), Offset(x + l.mw, y + mh)), Offset(x + u * 1.8f, y + u * 1.8f), Size(l.mw - u * 3.6f, mh - u * 3.6f), CornerRadius(u * 2.4f), alpha = o)
            box(Color(0xFF141832), x - u * 6, y + mh, l.mw + u * 12, u * 3.4f, u * 1.7f, o)
            box(Color(0xFF02041A), l.mx - u * 8, y + mh, u * 16, u * 1.3f, u * .6f, o)
            box(Color.White, x + u * 1.8f, y + u * 1.8f, l.mw - u * 3.6f, u * 5, u * 2.4f, .63f * o)
            for (k in intArrayOf(1, -1)) drawPath(Path().apply { for (i in 0..20) { val px = x + l.mw - u * 16 + i * u * .35f; val py = y + u * 4.3f + k * sin(i / 10f * PI_F) * u * 1.3f; if (i == 0) moveTo(px, py) else lineTo(px, py) } }, ink, o, Stroke(u * .6f))
            box(Color.White, x + u * 8, y + u * 12, u * 50, mh - u * 20, u * 2.6f, o)
            text("Notes", u * 4.4f, ink, x + u * 12, y + u * 19.6f, o)
            box(Color(0xFFB9C6FF), x + u * 11, y + u * 24, u * 44 * ease((now - 4.65f) / .3f) * (1 - ease((now - 6) / .3f)), u * 7, u, o)
            text("Table for two, 7 pm", u * 3.9f, ink, x + u * 12, y + u * 29, o)
            box(Color(0xFFDDE1F3), x + u * 12, y + u * 35, u * 38, u * 2.4f, u * 1.2f, o)
            box(Color(0xFFDDE1F3), x + u * 12, y + u * 41, u * 30, u * 2.4f, u * 1.2f, o)
            val pm = out((now - 7.5f) / .4f)
            if (pm > 0) {
                val z = u * 30 * mix(.6f, 1f, pm)
                box(Color.White, x + u * 76 - z / 2 - u * 1.2f, y + u * 34 - z * .38f - u * 1.2f, z + u * 2.4f, z * .76f + u * 2.4f, u * 2.4f, o * pm)
                photo(x + u * 76 - z / 2, y + u * 34 - z * .38f, z, z * .76f, u * 1.8f, o * pm)
            }
            val pw = l.ph * .49f; val px = l.px - pw / 2; val py = l.py - l.ph / 2; val w = l.ph / 100; val z = pw - w * 8
            box(Color(0xFF0B0D1C), px - w * 1.8f, py - w * 1.8f, pw + w * 3.6f, l.ph + w * 3.6f, w * 9.5f, o)
            box(Color(0xFFF5F6FD), px, py, pw, l.ph, w * 7.8f, o)
            box(Color(0xFF0B0D1C), l.px - w * 4, py + w * 2.4f, w * 8, w * 2, w, o)
            val ap = out((now - 5.65f) / .4f)
            if (ap > 0) {
                box(Color(0xFF2746E8), px + w * 4, py + w * (8 + 4 * ap), z, w * 12, w * 4, o * ap)
                text("Table for two, 7 pm", w * 3.9f, Color.White, px + w * 6.4f, py + w * (15.4f + 4 * ap), o * ap)
            }
            val lift = 1 + .09f * ease((now - 6.5f) / .3f) * (1 - ease((now - 7) / .3f))
            photo(l.px - z / 2 * lift, py + w * (41 - 12 * lift), z * lift, w * 24 * lift, w * 4, o)
            val af = out((now - 8.55f) / .35f)
            if (af > 0) {
                box(Color.White, px + w * 4, py + w * 58, z, w * 14, w * 4, o * af)
                icon(Kind.FILE, px + w * 11, py + w * 65, w * 8, o * af)
                text("Holiday.mov", w * 4.1f, ink, px + w * 17, py + w * 64.4f, o * af)
                text("4.2 GB", w * 3.7f, Color(0xFF555A7C), px + w * 17, py + w * 69.4f, o * af)
            }
        }
    }

    private fun DrawScope.finder(s: Size) {
        val k = ease(pose.frame)
        if (k < .01f) return
        val c = Offset(s.width / 2, s.height * if (layout(s).tall) .5f else .58f)
        val e = min(s.width, s.height) * mix(.42f, .28f, k)
        val l = e * .34f
        val r = e * .16f
        for (i in intArrayOf(-1, 1)) for (j in intArrayOf(-1, 1)) drawPath(Path().apply {
            moveTo(c.x + i * e, c.y + j * (e - l)); lineTo(c.x + i * e, c.y + j * (e - r))
            quadraticTo(c.x + i * e, c.y + j * e, c.x + i * (e - r), c.y + j * e); lineTo(c.x + i * (e - l), c.y + j * e)
        }, Color.White, k, Stroke(5f, cap = StrokeCap.Round))
    }

    private fun frac(x: Double) = (x - floor(x)).toFloat()
}

private val Coral = Color(0xFFFF8A68)

/** Stays silent when the phone is on silent or already playing something. */
class Sound(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val pool = SoundPool.Builder().setMaxStreams(6).setAudioAttributes(how).build()
    private val ids = mapOf("bloom" to R.raw.bloom, "ding" to R.raw.ding, "pluck0" to R.raw.pluck0, "pluck1" to R.raw.pluck1, "pluck2" to R.raw.pluck2, "pluck3" to R.raw.pluck3, "pluck4" to R.raw.pluck4)
        .mapValues { pool.load(context, it.value, 1) }
    private var player: MediaPlayer? = MediaPlayer.create(context, R.raw.film, how, audio.generateAudioSessionId())
    private var paused = false
    var on by mutableStateOf(audio.ringerMode == AudioManager.RINGER_MODE_NORMAL && !audio.isMusicActive)
        private set

    fun toggle() { on = !on; volume() }
    private fun volume() { val v = if (on) 1f else 0f; player?.setVolume(v, v) }
    fun film() { volume(); player?.start() }
    fun stopFilm() { player?.release(); player = null }
    fun play(name: String) { if (on) pool.play(ids.getValue(name), 1f, 1f, 1, 0, 1f) }
    fun pause() { if (player?.isPlaying == true) { player?.pause(); paused = true } }
    fun resume() { if (paused) player?.start(); paused = false }
    fun release() { stopFilm(); pool.release() }
}

@Composable
fun Welcome(show: Show, state: State, busy: Boolean, scan: () -> Unit, watched: () -> Unit, phones: () -> Unit, finish: () -> Unit) {
    val latest by rememberUpdatedState(state)
    var frame by remember { mutableIntStateOf(0) }
    LaunchedEffect(show) {
        var before = 0L
        while (true) withFrameNanos { now ->
            if (before != 0L) show.step(min(.05f, (now - before) / 1e9f), latest)
            before = now
            frame++
        }
    }
    LaunchedEffect(show.phase) { if (show.phase != Show.Phase.FILM) watched() }
    BackHandler(show.phase == Show.Phase.FILM) { show.skip() }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().pointerInput(show) {
            awaitEachGesture {
                while (true) for (c in awaitPointerEvent().changes) {
                    show.drag(c.previousPosition / density, c.position / density, Size(size.width / density, size.height / density))
                    if (!c.pressed) return@awaitEachGesture
                }
            }
        }) {
            frame
            scale(density, Offset.Zero) { show.draw(this, Size(size.width / density, size.height / density)) }
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.End) {
                Quiet(if (show.sound.on) "Sound on" else "Sound off", show.sound::toggle)
                if (show.phase == Show.Phase.FILM) Quiet("Skip", show::skip)
            }
            Spacer(Modifier.height(8.dp))
            frame
            show.words(state)?.let { Title(it) }
            Spacer(Modifier.weight(1f))
            when (show.phase) {
                Show.Phase.PAIR -> {
                    Pill(if (busy) "Pairing…" else "Scan code", !busy, scan)
                    Quiet("Pair with another phone", phones)
                }
                Show.Phase.DONE -> Pill("Start using Twining", true, finish)
                else -> {}
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun Title(w: Show.Words) {
    Column(Modifier.clearAndSetSemantics { contentDescription = listOfNotNull(w.title, w.detail).joinToString(" "); liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally) {
        var i = 0
        for (line in w.title.split(Regex("(?<=\\.) "))) FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally)) {
            for (word in line.split(" ")) {
                val k = out((w.age - i++ * .06f) / .45f)
                BasicText(word, Modifier.graphicsLayer { alpha = k * w.fade; translationY = ((1 - k) * 24 - (1 - w.fade) * 12) * density }, TextStyle(Color.White, 36.sp, FontWeight.Bold, letterSpacing = (-1).sp, lineHeight = 40.sp))
            }
        }
        if (w.detail != null) BasicText(w.detail, Modifier.padding(top = 8.dp).widthIn(max = 340.dp).graphicsLayer { alpha = out((w.age - .15f) / .45f) }, TextStyle(Color(0xDBFFFFFF), 17.sp, textAlign = TextAlign.Center, lineHeight = 23.sp))
    }
}

@Composable
private fun Quiet(label: String, act: () -> Unit) = Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = act).padding(horizontal = 14.dp), Alignment.Center) {
    BasicText(label, style = TextStyle(Color(0xDBFFFFFF), 15.sp, FontWeight.Medium))
}

@Composable
private fun Pill(label: String, on: Boolean, act: () -> Unit) = Box(Modifier.fillMaxWidth().widthIn(max = 480.dp).height(58.dp).clip(CircleShape).background(Color.White.copy(alpha = if (on) 1f else .6f)).clickable(enabled = on, role = Role.Button, onClick = act), Alignment.Center) {
    BasicText(label, style = TextStyle(Color(0xFF1A2FB4), 18.sp, FontWeight.SemiBold))
}
