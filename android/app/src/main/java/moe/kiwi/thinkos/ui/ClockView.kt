package moe.kiwi.thinkos.ui

import moe.kiwi.thinkos.core.WallClock
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import android.view.ViewParent
import moe.kiwi.thinkos.BuildConfig
import moe.kiwi.thinkos.R
import moe.kiwi.thinkos.anim.ClockSchedule
import moe.kiwi.thinkos.anim.ClockStats
import moe.kiwi.thinkos.anim.ClockTicker
import moe.kiwi.thinkos.anim.Motion
import moe.kiwi.thinkos.anim.MotionPrefs
import moe.kiwi.thinkos.anim.PropertyBreath
import moe.kiwi.thinkos.core.Attention
import moe.kiwi.thinkos.i18n.Formats
import moe.kiwi.thinkos.i18n.TimeLayout
import moe.kiwi.thinkos.tz.ZoneClock
import moe.kiwi.thinkos.tz.ZoneFormat
import moe.kiwi.thinkos.tz.ZoneNames
import moe.kiwi.thinkos.tz.Zones
import org.json.JSONObject
import java.util.Locale
import kotlin.math.*

/** One dial of the world clock. [label] overrides the OS's localised city name. */
data class ClockZone(val id: String, val label: String? = null)

/**
 * The live clock the OS offers every plugin. Time zones come from the bundled IANA database (so daylight
 * saving is right even where the ROM's is stale), text follows the system locale and 12/24-hour setting,
 * and city names come from the platform's CLDR data. Plugins choose a style, a format and the zones.
 */
class ClockView(context: Context, private val declaration: JSONObject, private val compact: Boolean) : View(context), ClockTicker.Listener {
    var palette = Palette.DARK
        set(value) { if (field != value) { field = value; dialTint.color = value.secondary; invalidate() } }
    var clockStyle = "digital"
        set(value) { if (field != value) { field = value; lastBucket = -1; updatePulse(); ClockTicker.rearm(); invalidate() } }

    private val dp = resources.displayMetrics.density
    private val dialTint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = palette.secondary }
    private val pulse = PropertyBreath(this, .82f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = PageTypefaces.light; fontFeatureSettings = "tnum" }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = PageTypefaces.regular }
    private val photoOutline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private var now = WallClock.now()
    private var lastBucket = -1L
    private var lastPeriod = 0L
    private var debugAttachedAt = 0L
    private var startupDrawReported = false
    private var debugSource = ClockStats.Source.ATTACH
    private var attention = Attention.AWAKE
    private var sun: JSONObject? = null
    private val daylight = DaylightPainter()

    fun setSun(value: JSONObject?) { sun = value; invalidate() }

    private var formatSpec = declaration.optString("format", "@time").ifBlank { "@time" }
    private var layout = TimeLayout.parse(Formats.pattern(formatSpec))
    private var zones: List<ClockZone> = declaration.optJSONArray("zones")?.let { array ->
        (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.optString("timezone")?.takeIf { it.isNotBlank() && "{{" !in it }?.let { ClockZone(it) } }
    }.orEmpty()

    private class Parts(val hour: String, val minute: String, val second: String?, val period: String?, val separator: String, val periodFirst: Boolean) {
        val main: String get() = hour + separator + minute + (second?.let { separator + it } ?: "")
    }
    private var parts = Parts("--", "--", null, null, ":", false)
    /** Roll transition: only the characters that changed move, clipped to their own cell, translation only. */
    private var rollFrom: String? = null
    private var rollStart = 0L
    private var rollMode = "roll"

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun setFormat(spec: String) {
        val next = spec.ifBlank { "@time" }
        if (next == formatSpec) return
        formatSpec = next
        refreshLocale()
    }

    fun setZones(next: List<ClockZone>) {
        if (next == zones) return
        zones = next
        lastBucket = -1
        invalidate()
    }

    /** Call when the system locale or 12/24-hour switch may have changed. */
    fun refreshLocale() {
        layout = TimeLayout.parse(Formats.pattern(formatSpec))
        lastBucket = -1
        invalidate()
    }

    /** How often what this face shows changes. */
    override val periodMillis: Long get() = when {
        attention == Attention.ASLEEP -> 60_000L
        clockStyle == "world" -> 60_000L
        clockStyle == "analog" || clockStyle == "float" -> 1_000L
        layout.second != null -> 1_000L
        else -> 60_000L
    }

    /** The heartbeat reached a boundary: [wall] is the time the frame being recorded is shown at. */
    override fun onTick(wall: Long) = showTime(wall, ClockStats.Source.TICKER)

    override fun onWallClockAdjusted(wall: Long) = showTime(wall, ClockStats.Source.TICKER, force = true)

    /** The stage's own tick. The heartbeat normally got there first; this only catches a face it missed. */
    fun tick(monotonic: Long, level: Attention) {
        val moved = level != attention
        attention = level
        if (moved) ClockTicker.rearm()
        showTime(ClockSchedule.displayed(WallClock.now()), ClockStats.Source.STAGE)
        updatePulse()
    }

    private fun showTime(wall: Long, source: ClockStats.Source, force: Boolean = false) {
        val level = attention
        val interval = periodMillis
        val bucket = ClockSchedule.bucket(wall, interval)
        if (!ClockSchedule.acceptsBucket(bucket, ClockSchedule.bucket(now, interval), force)) return
        if (force || bucket != lastBucket || interval != lastPeriod) {
            val first = lastBucket < 0L
            lastBucket = bucket
            lastPeriod = interval
            now = wall
            if (BuildConfig.DEBUG) debugSource = source
            val synced = wall >= SYNCED_AFTER
            val home = Zones.home()
            // The dial reads ZoneClock.fields(now); formatting digital cells here only delays its boundary frame.
            if (clockStyle == "analog") {
                contentDescription = if (synced) ZoneFormat.format("@time", wall, home) else "--:--"
                invalidate()
                return
            }
            val next = if (synced) Parts(
                ZoneFormat.format(layout.hour, wall, home), ZoneFormat.format(layout.minute, wall, home),
                layout.second?.let { ZoneFormat.format(it, wall, home) }, layout.period?.let { ZoneFormat.format(it, wall, home) },
                layout.separator, layout.periodFirst,
            ) else Parts("--", "--", null, null, ":", false)
            val changed = next.main != parts.main || next.period != parts.period
            if (changed && !first && clockStyle == "digital" && MotionPrefs.clock != "none" && next.main.length == parts.main.length &&
                (level == Attention.AWAKE || level == Attention.ENGAGED) && android.animation.ValueAnimator.areAnimatorsEnabled()
            ) { rollFrom = parts.main; rollStart = SystemClock.uptimeMillis(); rollMode = MotionPrefs.clock }
            parts = next
            if (changed || first) contentDescription = if (synced) ZoneFormat.format("@time", wall, home) else "--:--"
            if (first || changed || clockStyle == "solar" || clockStyle == "world" || clockStyle == "float") invalidate()
        }
    }

    private fun updatePulse() {
        val active = isShown && windowVisibility == VISIBLE && isAttachedToWindow && clockStyle == "digital" &&
            (attention == Attention.AWAKE || attention == Attention.ENGAGED) && android.animation.ValueAnimator.areAnimatorsEnabled()
        val desiredLayer = if (active) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        if (layerType != desiredLayer) setLayerType(desiredLayer, null)
        if (active) pulse.start()
        else {
            pulse.stop()
            alpha = 1f
        }
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) {
            if (BuildConfig.DEBUG) debugAttachedAt = SystemClock.uptimeMillis()
            lastBucket = -1
            showTime(ClockSchedule.displayed(WallClock.now()), ClockStats.Source.ATTACH, force = true)
            ClockTicker.add(this)
        } else {
            ClockTicker.remove(this)
        }
        updatePulse()
    }
    override fun onDetachedFromWindow() {
        ClockTicker.remove(this)
        pulse.stop()
        if (layerType != LAYER_TYPE_NONE) setLayerType(LAYER_TYPE_NONE, null)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        if (BuildConfig.DEBUG && lastBucket >= 0) {
            ClockStats.drawn(System.identityHashCode(this), periodMillis, lastBucket, attention, this,
                SystemClock.uptimeMillis() - debugAttachedAt, debugSource, now)
        }
        paint.color = palette.primary
        if (now < SYNCED_AFTER && clockStyle != "float") { text(canvas, "--:--", width / 2f, height / 2f, min(width * .25f, height * .5f)); return }
        when (clockStyle) {
            "analog" -> {
                cachedDial(canvas)
                analog(canvas, width / 2f, height / 2f, min(width, height) * .44f, Zones.home(), true)
            }
            "solar" -> solar(canvas)
            "world" -> world(canvas)
            "float" -> digital(canvas)
            else -> digital(canvas)
        }
        if (!startupDrawReported && canvas.isHardwareAccelerated && isShown && windowVisibility == VISIBLE) {
            val frameTime = drawingTime
            if (frameTime <= 0L) return
            startupDrawReported = true
            var ancestor: ViewParent? = parent
            while (ancestor != null && ancestor !is ThinkStage) ancestor = ancestor.parent
            (ancestor as? ThinkStage)?.startupClockDrawn(frameTime)
        }
    }

    private fun drawMain(canvas: Canvas, text: String, x: Float, baseline: Float) {
        if (clockStyle == "float") { drawClockText(canvas, text, x, baseline, paint); return }
        val from = rollFrom
        if (from == null || from.length != text.length) { canvas.drawText(text, x, baseline, paint); return }
        val t = ((SystemClock.uptimeMillis() - rollStart).toFloat() / Motion.NUMBER).coerceIn(0f, 1f)
        if (t >= 1f) { rollFrom = null; canvas.drawText(text, x, baseline, paint); return }
        val e = Motion.EASE.getInterpolation(t)
        val top = baseline + paint.ascent()
        val bottom = baseline + paint.descent()
        val h = bottom - top
        val base = paint.color
        fun glyph(source: String, i: Int, cx: Float, dy: Float, alpha: Float) {
            paint.color = base
            paint.alpha = (255 * alpha).toInt()
            canvas.drawText(source, i, i + 1, cx, baseline + dy, paint)
        }
        for (i in text.indices) {
            val cx = x + paint.measureText(text, 0, i)
            if (text[i] == from[i]) { glyph(text, i, cx, 0f, 1f); continue }
            val w = paint.measureText(text, i, i + 1)
            canvas.save()
            when (rollMode) {
                "fade" -> { glyph(from, i, cx, 0f, 1 - e); glyph(text, i, cx, 0f, e) }
                "drop" -> { glyph(from, i, cx, h * .25f * e, 1 - e); glyph(text, i, cx, -h * .25f * (1 - e), e) }
                "zoom" -> {
                    val mx = cx + w / 2f
                    val my = (top + bottom) / 2f
                    canvas.save(); canvas.scale(1f + .3f * e, 1f + .3f * e, mx, my); glyph(from, i, cx, 0f, 1 - e); canvas.restore()
                    canvas.scale(.7f + .3f * e, .7f + .3f * e, mx, my); glyph(text, i, cx, 0f, e)
                }
                "flip" -> {
                    val my = (top + bottom) / 2f
                    if (t < .5f) { canvas.scale(1f, 1f - t * 2f, cx, my); glyph(from, i, cx, 0f, 1f) }
                    else { canvas.scale(1f, t * 2f - 1f, cx, my); glyph(text, i, cx, 0f, 1f) }
                }
                else -> {
                    canvas.clipRect(cx, top, cx + w, bottom)
                    glyph(from, i, cx, -e * h, 1f)
                    glyph(text, i, cx, (1 - e) * h, 1f)
                }
            }
            canvas.restore()
        }
        paint.color = base
        postInvalidateOnAnimation()
    }

    private fun digital(canvas: Canvas) {
        val p = parts
        val photo = clockStyle == "float"
        val portrait = !photo && !compact && height > width * 1.1f && p.second == null
        if (portrait) {
            val size = min(width * .67f, height * .39f)
            text(canvas, p.hour, width / 2f, height * .31f, size)
            text(canvas, p.minute, width / 2f, height * .72f, size)
            p.period?.let { text(canvas, it, width / 2f, height * .93f, size * .22f, palette.secondary) }
            return
        }
        val size = min(height * (if (compact) .61f else .76f), width / 2.65f)
        paint.textSize = size
        val period = p.period
        val gap = size * .12f
        val periodSize = size * .3f
        val labelWidth = if (period == null) 0f else { labelPaint.textSize = periodSize; labelPaint.measureText(period) + gap }
        val total = paint.measureText(p.main) + labelWidth
        val available = if (photo) (width - 2 * dp).coerceAtLeast(0f) else width * .94f
        val fit = if (total > available) available / total else 1f
        paint.textSize = size * fit
        labelPaint.textSize = periodSize * fit
        val mainWidth = paint.measureText(p.main)
        val periodWidth = if (period == null) 0f else labelPaint.measureText(period) + gap * fit
        val start = if (photo) width - dp - mainWidth - periodWidth else (width - (mainWidth + periodWidth)) / 2f
        val baseline = height / 2f - (paint.ascent() + paint.descent()) / 2
        paint.textAlign = Paint.Align.LEFT
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = palette.secondary
        paint.color = palette.primary
        if (period != null && p.periodFirst) {
            drawClockText(canvas, period, start, baseline, labelPaint)
            drawMain(canvas, p.main, start + periodWidth, baseline)
        } else {
            drawMain(canvas, p.main, start, baseline)
            if (period != null) drawClockText(canvas, period, start + mainWidth + gap * fit, baseline, labelPaint)
        }
    }

    private fun text(canvas: Canvas, value: String, cx: Float, cy: Float, size: Float, color: Int = palette.primary, maxWidth: Float = width * .94f, p: Paint = paint) {
        p.color = color
        p.textSize = size
        p.textAlign = Paint.Align.CENTER
        val measured = p.measureText(value)
        if (measured > maxWidth) p.textSize = size * maxWidth / measured
        drawClockText(canvas, value, cx, cy - (p.ascent() + p.descent()) / 2, p)
    }

    /** Photo clocks stay white on either theme; a narrow black contour survives bright photo detail. */
    private fun drawClockText(canvas: Canvas, value: String, x: Float, baseline: Float, p: Paint) {
        if (clockStyle != "float") { canvas.drawText(value, x, baseline, p); return }
        photoOutline.set(p)
        photoOutline.color = 0xBB000000.toInt()
        photoOutline.style = Paint.Style.STROKE
        photoOutline.strokeWidth = 1.25f * dp
        photoOutline.strokeJoin = Paint.Join.ROUND
        canvas.drawText(value, x, baseline, photoOutline)
        val color = p.color
        p.color = Color.WHITE
        canvas.drawText(value, x, baseline, p)
        p.color = color
    }

    private fun analog(canvas: Canvas, cx: Float, cy: Float, r: Float, zone: ZoneClock, seconds: Boolean) {
        val f = zone.fields(now)
        fun hand(angle: Double, length: Float, stroke: Float, color: Int) {
            line.strokeWidth = stroke; line.color = color; line.alpha = 255
            canvas.drawLine(cx, cy, cx + (cos(angle - Math.PI / 2) * length).toFloat(), cy + (sin(angle - Math.PI / 2) * length).toFloat(), line)
        }
        hand(((f.hour % 12) + f.minute / 60.0) * Math.PI / 6, r * .50f, r * .04f, palette.primary)
        hand((f.minute + f.second / 60.0) * Math.PI / 30, r * .76f, r * .027f, palette.primary)
        if (seconds && attention != Attention.ASLEEP) hand(f.second * Math.PI / 30, r * .80f, r * .009f, palette.accent)
        paint.color = palette.accent
        canvas.drawCircle(cx, cy, r * .04f, paint)
    }

    private fun drawDialStamp(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val stamp = DialStampCache.get(r, dp) ?: return
        canvas.drawBitmap(stamp, cx - stamp.width / 2f, cy - stamp.height / 2f, dialTint)
    }

    private fun cachedDial(canvas: Canvas) {
        if (width > 0 && height > 0) drawDialStamp(canvas, width / 2f, height / 2f, min(width, height) * .44f)
    }

    private fun solar(canvas: Canvas) {
        val cx = width / 2f
        val cy = height * .40f
        val r = min(width * .35f, height * .30f)
        daylight.draw(canvas, cx, cy, r, sun, now, palette, dp)
        // The time sits inside the ring: with seconds it is far wider than HH:MM, so size it to the ring's inner width.
        val inside = (2 * r - 44 * dp).coerceAtLeast(0f)
        paint.textSize = min(width * .22f, height * .21f)
        val fit = paint.measureText(parts.main)
        val size = if (fit > inside && fit > 0f) paint.textSize * inside / fit else paint.textSize
        text(canvas, parts.main, cx, cy, size, maxWidth = inside)
        val zone = Zones.clock(sun?.optString("timezone"))
        fun event(key: String) = (sun?.opt(key) as? Number)?.toLong()?.let { ZoneFormat.format("@time", it, zone) } ?: "—"
        text(canvas, "↑ ${event("sunrise")}     ↓ ${event("sunset")}", cx, height * .83f,
            min(width * .075f, height * .08f), palette.secondary)
    }

    private fun world(canvas: Canvas) {
        val shown = zones.take(4).ifEmpty { listOf(ClockZone(Zones.home().id)) }
        val count = shown.size
        val columns = if (width > height) count else min(count, 2)
        val rows = ceil(count / columns.toDouble()).toInt()
        val cellW = width.toFloat() / columns
        val cellH = height.toFloat() / rows
        val radius = min(cellW * .33f, cellH * .24f)
        for (i in shown.indices) drawDialStamp(canvas, (i % columns + .5f) * cellW, (i / columns + .36f) * cellH, radius)
        val home = Zones.home()
        val locale = Locale.getDefault()
        val density = resources.displayMetrics.scaledDensity
        for ((i, zone) in shown.withIndex()) {
            val clock = Zones.clock(zone.id)
            val cx = (i % columns + .5f) * cellW
            val top = (i / columns) * cellH
            analog(canvas, cx, top + .36f * cellH, radius, clock, false)
            val type = clock.typeAt(now)
            val dayLabel = when (clock.dayDelta(now, home)) {
                -1 -> context.getString(R.string.day_yesterday)
                1 -> context.getString(R.string.day_tomorrow)
                else -> context.getString(R.string.day_today)
            }
            val detail = buildString {
                append(dayLabel).append("  ").append(ZoneFormat.offsetLabel(type.offset))
                if (type.dst) append("  ").append(context.getString(R.string.form_tz_dst))
            }
            val room = cellW * .92f
            text(canvas, ZoneFormat.format("@time", now, clock, locale), cx, top + .70f * cellH, min(28f * density, cellW * .16f), palette.primary, room)
            text(canvas, zone.label ?: ZoneNames.city(clock.id, locale), cx, top + .81f * cellH, min(20f * density, cellW * .12f), palette.primary, room, labelPaint)
            text(canvas, detail, cx, top + .91f * cellH, min(14f * density, cellW * .09f), palette.secondary, room, labelPaint)
        }
    }

    companion object { private const val SYNCED_AFTER = 1_577_836_800_000L } // 2020-01-01, see known issue #2.
}

/** Tiny bounded ALPHA_8 dial stamps shared across analog & world clocks (replaces full-screen 1 MB caches). */
private object DialStampCache {
    private data class Key(val radiusPx: Int, val densityBits: Int)
    private val cache = object : LinkedHashMap<Key, Bitmap>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Bitmap>?) = size > 6
    }

    fun get(radius: Float, dp: Float): Bitmap? {
        val rInt = radius.roundToInt()
        if (rInt <= 0) return null
        val key = Key(rInt, dp.toBits())
        cache[key]?.let { return it }
        val stroke = dp * 1.4f
        val pad = ceil(stroke + 2f).toInt()
        val size = (rInt + pad) * 2
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8).apply { density = Bitmap.DENSITY_NONE }
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        val cy = size / 2f
        val r = rInt.toFloat()
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = stroke
            color = Color.WHITE
            alpha = 60
        }
        canvas.drawCircle(cx, cy, r, line)
        val cosTable = AeroClockView.DIAL_COS
        val sinTable = AeroClockView.DIAL_SIN
        for (i in 0..59) {
            val major = i % 5 == 0
            val inner = r - (if (major) r * .11f else r * .04f)
            val outer = r * .96f
            line.alpha = if (major) 170 else 60
            canvas.drawLine(cx + cosTable[i] * inner, cy + sinTable[i] * inner, cx + cosTable[i] * outer, cy + sinTable[i] * outer, line)
        }
        bitmap.prepareToDraw()
        cache[key] = bitmap
        return bitmap
    }
}
