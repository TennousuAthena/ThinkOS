package moe.kiwi.thinkos.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import moe.kiwi.thinkos.R
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * `toggle` and `slider`: the controls of the control sheet (ADR-035). The toggle only reports taps to its plugin; the slider
 * changes the device's own levels itself, because a finger on a slider must not wait for a Lua call.
 */
internal object DeviceComponents {
    fun createToggle(context: Context, declaration: JSONObject): RenderComponent = ToggleComponent(context, declaration)

    /** The sliders move system levels, so they only exist for the plugin that holds `system.device`. */
    fun createSlider(context: Context, pluginId: String, declaration: JSONObject, levels: DeviceLevels,
                     capabilityCheck: (String, String) -> Boolean): RenderComponent? {
        if (declaration.optString("type") != "slider") return null
        val allowed = { capabilityCheck(pluginId, "system.device") }
        if (!allowed()) return null
        return SliderComponent(context, declaration.optString("level"), levels, allowed)
    }

    /** The glyph and text colour on a filled button: whichever of white and black reads better on [fill]. */
    fun onFill(fill: Int): Int = if (TileColor.contrast(fill, Color.WHITE) >= TileColor.contrast(fill, Color.BLACK)) Color.WHITE else Color.BLACK
}

/** Flat capsule backdrop for panel text actions; keeps the full 48 dp touch target without altering TextView padding. */
internal class PanelPillDrawable(private val dp: Float) : Drawable() {
    var palette = Palette.DARK
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var pressed = false

    override fun isStateful(): Boolean = true
    override fun onStateChange(state: IntArray): Boolean {
        val next = android.R.attr.state_pressed in state
        if (next == pressed) return false
        pressed = next
        invalidateSelf()
        return true
    }
    override fun getPadding(padding: Rect): Boolean = false
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val insetY = ((b.height() - 38 * dp) / 2f).coerceAtLeast(0f)
        rect.set(b.left.toFloat(), b.top + insetY, b.right.toFloat(), b.bottom - insetY)
        val radius = rect.height() / 2f
        paint.color = if (pressed) PanelStyle.pressedControlSurface(palette) else PanelStyle.controlSurface(palette)
        canvas.drawRoundRect(rect, radius, radius, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Required by Drawable on API 27")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private class ToggleComponent(context: Context, private val definition: JSONObject) : RenderComponent {
    private val button = ToggleView(context)
    private val icon = Binding.compile(definition.optString("icon"))
    private val label = Binding.compile(definition.optString("label"))
    private val on = (definition.opt("on") as? String)?.let(Binding::compile)
    private val fixedOn = definition.opt("on") as? Boolean ?: false
    override val view: View get() = button
    override val defaultWeight = 1.0
    override val interactive = true

    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        button.glyph = icon.render(snapshot, variant, strings)
        button.text = label.render(snapshot, variant, strings)
        button.on = if (on != null) on.render(snapshot, variant, strings).let { it == "true" || it == "1" } else fixedOn
    }
    override fun colors(value: Palette) { button.palette = value }
}

/** A flat rounded-rectangle control tile containing a glyph and a single-line label. */
private class ToggleView(context: Context) : View(context) {
    var glyph = ""
        set(value) { if (field != value) { field = value; icon = Glyphs.drawable(context, value); invalidate() } }
    private var icon: Drawable? = null
    var text = ""
        set(value) { if (field != value) { field = value; ellipsizedKey = -1; contentDescription = value; invalidate() } }
    var on = false
        set(value) { if (field != value) { field = value; ellipsizedKey = -1; invalidate() } }
    var palette = Palette.DARK
        set(value) { if (field != value) { field = value; invalidate() } }
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRect = RectF()
    private val labelPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TextScale.CAPTION * resources.displayMetrics.scaledDensity
        typeface = PageTypefaces.regular
    }
    private var ellipsizedText = ""
    private var ellipsizedKey = -1

    init { isClickable = true; isFocusable = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((108 * dp).toInt(), widthMeasureSpec), resolveSize((68 * dp).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val cx = width / 2f
        val cy = height / 2f
        val save = if (isPressed) canvas.save().also { canvas.scale(.96f, .96f, cx, cy) } else -1

        val radius = min(PanelStyle.TILE_RADIUS_DP * dp, min(width, height) / 2f)
        cardRect.set(0f, 0f, width.toFloat(), height.toFloat())
        fill.color = when {
            on -> PanelStyle.activeFill(palette)
            isPressed -> PanelStyle.pressedControlSurface(palette)
            else -> PanelStyle.controlSurface(palette)
        }
        canvas.drawRoundRect(cardRect, radius, radius, fill)

        val fg = if (on) PanelStyle.activeForeground(palette) else palette.primary
        val labelColor = if (on) PanelStyle.activeForeground(palette) else PanelStyle.offLabel(palette)
        labelPaint.typeface = if (on) PageTypefaces.medium else PageTypefaces.regular
        labelPaint.color = labelColor

        val iconSize = min(24 * dp, min(width * .34f, height * .40f))
        val textHeight = labelPaint.descent() - labelPaint.ascent()
        val gap = 6 * dp
        val top = ((height - (iconSize + gap + textHeight)) / 2f).coerceAtLeast(4 * dp)
        val iconHalf = iconSize / 2f
        val iconCy = top + iconHalf
        icon?.let {
            it.setTint(fg)
            it.setBounds((cx - iconHalf).roundToInt(), (iconCy - iconHalf).roundToInt(),
                (cx + iconHalf).roundToInt(), (iconCy + iconHalf).roundToInt())
            it.draw(canvas)
        }

        val avail = (width - 16 * dp).coerceAtLeast(0f)
        val key = (avail.roundToInt() shl 1) or (if (on) 1 else 0)
        if (ellipsizedKey != key) {
            ellipsizedKey = key
            ellipsizedText = TextUtils.ellipsize(text, labelPaint, avail, TextUtils.TruncateAt.END).toString()
        }
        canvas.drawText(ellipsizedText, cx, top + iconSize + gap - labelPaint.ascent(), labelPaint)
        if (save != -1) canvas.restoreToCount(save)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.ToggleButton"
        info.isCheckable = true
        info.isChecked = on
    }
}

private class SliderComponent(context: Context, private val level: String, levels: DeviceLevels, allowed: () -> Boolean) : RenderComponent {
    private val bar = LevelSlider(context, level == "brightness", levels, allowed)
    override val view: View get() = bar
    override val defaultWeight = 1.0
    override val interactive = true
    override val handlesTap = true
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) = bar.reread()
    override fun colors(value: Palette) { bar.palette = value }
    override fun capturesHorizontalAt(x: Float, y: Float) = true
    override fun localeChanged() { bar.contentDescription = bar.context.getString(if (level == "brightness") R.string.media_brightness else R.string.media_volume) }
    init { localeChanged() }
}

/**
 * A flat rounded slider bar with a glyph and a 4 dp track (`Stroke.TRACK`). The accessible range carries the percentage.
 * It writes the system level as the finger moves and picks up changes made elsewhere while it is on screen.
 */
internal class LevelSlider(context: Context, private val brightness: Boolean, private val levels: DeviceLevels, private val allowed: () -> Boolean) : View(context) {
    var palette = Palette.DARK
        set(value) { field = value; invalidate() }
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val pillRect = RectF()
    private val brightnessIcon = Glyphs.drawable(context, "brightness")
    private val volumeIcon = Glyphs.drawable(context, "volume")
    private val mutedIcon = Glyphs.drawable(context, "volume-off")
    private var shown = 0f
    private var applied = -1f
    private var dragging = false
    private val poll = object : Runnable {
        override fun run() {
            if (!dragging) reread()
            if (isShown) postDelayed(this, 500)
        }
    }

    init { layoutDirection = LAYOUT_DIRECTION_LTR; isClickable = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    /** The track covers the range the device allows: brightness never goes below its configured minimum. */
    private fun toFraction(level: Float): Float {
        if (!brightness) return level
        val low = levels.minimumBrightness
        return ((level - low) / (1f - low)).coerceIn(0f, 1f)
    }
    private fun fromFraction(fraction: Float): Float {
        if (!brightness) return fraction
        val low = levels.minimumBrightness
        return low + fraction * (1f - low)
    }
    private fun left() = (52 * dp).coerceAtMost(width * .35f)
    private fun right() = (width - 22 * dp).coerceAtLeast(left() + 1f)

    fun reread() {
        val next = toFraction(if (brightness) levels.brightness else levels.volume)
        if (next != shown) { shown = next; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); reread(); post(poll) }
    override fun onDetachedFromWindow() { removeCallbacks(poll); super.onDetachedFromWindow() }
    override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); if (isVisible) { reread(); removeCallbacks(poll); post(poll) } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((240 * dp).toInt(), widthMeasureSpec), resolveSize((56 * dp).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val cy = height / 2f
        val surfaceColor = PanelStyle.controlSurface(palette)
        val activeColor = PanelStyle.activeFill(palette)
        val radius = min(PanelStyle.TILE_RADIUS_DP * dp, min(width, height) / 2f)
        pillRect.set(0f, 0f, width.toFloat(), height.toFloat())
        paint.style = Paint.Style.FILL
        paint.color = surfaceColor
        canvas.drawRoundRect(pillRect, radius, radius, paint)

        val size = min(24 * dp, height * .46f)
        val iconLeft = 16 * dp
        (if (brightness) brightnessIcon else if (shown <= 0f) mutedIcon else volumeIcon)?.let {
            it.setTint(if (dragging) activeColor else palette.primary)
            it.setBounds(iconLeft.roundToInt(), (cy - size / 2).roundToInt(),
                (iconLeft + size).roundToInt(), (cy + size / 2).roundToInt())
            it.draw(canvas)
        }
        val trackLeft = left()
        val trackRight = right()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = Stroke.TRACK * dp
        paint.color = PanelStyle.sliderRail(palette)
        canvas.drawLine(trackLeft, cy, trackRight, cy, paint)
        val x = trackLeft + (trackRight - trackLeft) * shown.coerceIn(0f, 1f)
        paint.color = activeColor
        canvas.drawLine(trackLeft, cy, x, cy, paint)
        paint.style = Paint.Style.FILL
        paint.color = surfaceColor
        canvas.drawCircle(x, cy, if (dragging) 13 * dp else 10 * dp, paint)
        paint.color = activeColor
        canvas.drawCircle(x, cy, if (dragging) 11 * dp else 8 * dp, paint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val value = if (brightness) fromFraction(shown) else shown
        info.className = android.widget.SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            if (brightness) levels.minimumBrightness else 0f, 1f, value)
        info.text = NumberFormat.getPercentInstance(Locale.getDefault()).format(value.toDouble())
    }

    private fun move(x: Float, final: Boolean) {
        shown = ((x - left()) / (right() - left())).coerceIn(0f, 1f)
        // Preview brightness during active drag and write settings once on release (avoids repeated settings/foreignPanel churn).
        if (final) {
            if (allowed()) {
                if (brightness) {
                    levels.previewBrightness(null)
                    levels.brightness = fromFraction(shown)
                } else levels.volume = shown
            }
            applied = shown
        } else if (abs(shown - applied) >= .02f) {
            if (allowed()) {
                if (brightness) levels.previewBrightness(fromFraction(shown))
                else levels.volume = shown
            }
            applied = shown
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); dragging = true; move(event.x, false) }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                move(event.x, false)
                moe.kiwi.thinkos.perf.InputTrace.applied(moe.kiwi.thinkos.perf.InputTrace.SLIDER, event.x)
            }
            MotionEvent.ACTION_UP -> if (dragging) { move(event.x, true); dragging = false; reread() }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging && brightness && allowed()) levels.previewBrightness(null)
                dragging = false; reread(); invalidate()
            }
        }
        return true
    }
}
