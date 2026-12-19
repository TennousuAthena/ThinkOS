package moe.kiwi.thinkos.ui

import moe.kiwi.thinkos.core.WallClock
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import moe.kiwi.thinkos.core.Attention
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.min
import kotlin.math.sqrt

/** Fixed native components; none reads coordinates, network, files or a plugin's private channel. */
internal object BuiltinComponents {
    fun create(context: Context, definition: JSONObject, compact: Boolean,
               owner: String, images: ((JSONObject) -> RenderComponent?)? = null, tap: (String, Int?) -> Unit): RenderComponent? = when (definition.optString("type")) {
        "progress" -> ProgressComponent(context, definition)
        "chart" -> ChartComponent(context, definition)
        "list" -> ListComponent(context, definition, compact, owner, images, tap)
        "strip" -> StripComponent(context, definition)
        "grid" -> GridComponent(context, definition, images, tap)
        "tabs" -> TabsComponent(context, definition, tap)
        "toggle" -> DeviceComponents.createToggle(context, definition)
        "daylight" -> DaylightComponent(context, definition)
        "moon" -> MoonComponent(context, definition)
        else -> null
    }
}

/** Compiled scalar bindings keep JSON/state parsing off draw calls. */
internal class ScalarBinding(private val value: Any?, private val fallback: Double? = null) {
    private val template = (value as? String)?.let(Binding::compile)
    fun number(snapshot: JSONObject, variant: String, strings: (String) -> String?, item: JSONObject? = null): Double? =
        (if (template != null) template.render(snapshot, variant, strings, item).toDoubleOrNull()
        else (value as? Number)?.toDouble() ?: fallback)?.takeIf(Double::isFinite)
}

internal object ComponentData {
    private val exactBinding = Regex("^\\{\\{\\s*([A-Za-z][A-Za-z0-9_.]*)\\s*\\}\\}$")
    fun array(value: Any?, snapshot: JSONObject): JSONArray? {
        if (value is JSONArray) return value
        val raw = value as? String ?: return null
        val path = exactBinding.matchEntire(raw)?.groupValues?.get(1) ?: raw
        return Binding.lookup(snapshot, path) as? JSONArray
    }
}

private abstract class DrawingComponent(context: Context) : View(context), RenderComponent {
    final override val view: View get() = this
    protected val dp = resources.displayMetrics.density
    protected var palette = Palette.DARK
    protected open val contentHeight: Int get() = (120 * dp).toInt()
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }
    override fun colors(value: Palette) { palette = value; invalidate() }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((160 * dp).toInt(), widthMeasureSpec), resolveSize(contentHeight, heightMeasureSpec))
    }
}

/**
 * The track and the filled part of a range bar, and a dot for one value. The same drawing for a progress bar in range mode
 * and for the bar at the end of a list row, so bars in different places read the same. The track is inset by the dot's radius
 * so that a dot at either end is not cut off, and a bar of no length is still seen as a dot. Mirrored for right-to-left text.
 */
internal fun drawRange(canvas: Canvas, paint: Paint, left: Float, right: Float, y: Float, span: RenderGeometry.RangeSpan?,
                       palette: Palette, dp: Float, rtl: Boolean) {
    val edge = (MARKER_RADIUS * dp).coerceAtMost((right - left) / 2f)
    val a = left + edge
    val b = (right - edge).coerceAtLeast(a)
    fun place(fraction: Double): Float = if (rtl) b - (b - a) * fraction.toFloat() else a + (b - a) * fraction.toFloat()
    paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND; paint.strokeWidth = Stroke.TRACK * dp
    paint.color = palette.divider
    canvas.drawLine(a, y, b, y, paint)
    if (span == null) return
    val first = place(span.start); val second = place(span.end)
    paint.color = palette.accent
    canvas.drawLine(first, y, if (first == second) second + .01f else second, y, paint)
    span.marker?.let {
        paint.style = Paint.Style.FILL; paint.color = palette.primary
        canvas.drawCircle(place(it), y, MARKER_RADIUS * dp, paint)
    }
}
private const val MARKER_RADIUS = 5f
private const val RANGE_BAR_HEIGHT = 12f
private const val RANGE_LABEL = 28f
private const val RANGE_ROW = 52f
private const val RANGE_TITLE = 64f
private const val RANGE_ICON = 28f
private const val RANGE_NOTE = 40f

private class ProgressComponent(context: Context, private val definition: JSONObject) : DrawingComponent(context) {
    private val ring = definition.optString("style", "bar") == "ring"
    private val value = ScalarBinding(definition.opt("value"))
    private val maximum = ScalarBinding(definition.opt("max"), 1.0)
    /** `min`, `from` or `marker` make a bar a range on a scale instead of a fraction from zero (ignored by rings). */
    private val rangeMode = !ring && (definition.has("min") || definition.has("from") || definition.has("marker"))
    private val minimum = ScalarBinding(definition.opt("min"), 0.0)
    private val origin = ScalarBinding(definition.opt("from"))
    private val marker = ScalarBinding(definition.opt("marker"))
    private var span: RenderGeometry.RangeSpan? = null
    private var fraction: Double? = null
    private var percent = "—"
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    override val defaultWeight: Double get() = 0.0
    override val contentHeight: Int get() = ((if (ring) 112 else 24) * dp).toInt()
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        if (rangeMode) {
            val low = minimum.number(snapshot, variant, strings)
            val to = value.number(snapshot, variant, strings)
            val from = origin.number(snapshot, variant, strings) ?: low
            span = RenderGeometry.range(from, to, low, maximum.number(snapshot, variant, strings), marker.number(snapshot, variant, strings))
            val format = NumberFormat.getInstance(Locale.getDefault())
            contentDescription = if (span == null || from == null || to == null) "—" else format.format(minOf(from, to)) + " – " + format.format(maxOf(from, to))
            invalidate()
            return
        }
        fraction = RenderGeometry.progress(value.number(snapshot, variant, strings), maximum.number(snapshot, variant, strings))
        percent = fraction?.let { NumberFormat.getPercentInstance(Locale.getDefault()).format(it) } ?: "—"
        contentDescription = percent
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        line.strokeWidth = min(Stroke.TRACK * dp, min(width, height) / 3f)
        line.color = palette.divider
        if (ring) {
            val radius = ((min(width, height) - line.strokeWidth) / 2f - 4 * dp).coerceAtLeast(0f)
            val cx = width / 2f; val cy = height / 2f
            canvas.drawCircle(cx, cy, radius, line)
            fraction?.let {
                line.color = palette.accent
                canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, -90f, (it * 360).toFloat(), false, line)
            }
            label.color = palette.primary; label.textSize = TextScale.BODY * resources.displayMetrics.scaledDensity
            canvas.drawText(percent, cx, cy - (label.ascent() + label.descent()) / 2, label)
        } else if (rangeMode) {
            drawRange(canvas, line, 0f, width.toFloat(), height / 2f, span, palette, dp, layoutDirection == LAYOUT_DIRECTION_RTL)
        } else {
            val start = line.strokeWidth / 2; val end = (width - start).coerceAtLeast(start)
            canvas.drawLine(start, height / 2f, end, height / 2f, line)
            fraction?.takeIf { it > 0 }?.let {
                line.color = palette.accent
                canvas.drawLine(start, height / 2f, start + ((end - start) * it).toFloat(), height / 2f, line)
            }
        }
    }
}

private class ChartComponent(context: Context, private val definition: JSONObject) : DrawingComponent(context) {
    private val style = definition.optString("style", "line")
    private val minimum = ScalarBinding(definition.opt("min"))
    private val maximum = ScalarBinding(definition.opt("max"))
    private val selected = ScalarBinding(definition.opt("highlight"))
    private var values = emptyList<Double?>()
    private var low: Double? = null
    private var high: Double? = null
    private var highlight: Int? = null
    private var projection = RenderGeometry.chart(emptyList(), 0.0, 0.0)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        val series = ComponentData.array(definition.opt("values"), snapshot)
        values = (0 until minOf(series?.length() ?: 0, 168)).map { (series?.opt(it) as? Number)?.toDouble()?.takeIf(Double::isFinite) }
        low = minimum.number(snapshot, variant, strings); high = maximum.number(snapshot, variant, strings)
        highlight = selected.number(snapshot, variant, strings)?.takeIf { it >= 1 && it == Math.rint(it) }?.toInt()?.minus(1)
        project()
        contentDescription = values.filterNotNull().joinToString(", ") { NumberFormat.getInstance(Locale.getDefault()).format(it) }
        invalidate()
    }
    private fun project() {
        projection = RenderGeometry.chart(values, (width - 24 * dp).coerceAtLeast(0f).toDouble(),
            (height - 24 * dp).coerceAtLeast(0f).toDouble(), low, high)
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { project() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save(); canvas.translate(12 * dp, 12 * dp)
        val plotWidth = (width - 24 * dp).coerceAtLeast(0f)
        stroke.color = palette.accent; stroke.strokeWidth = Stroke.ICON * dp
        fill.color = palette.accent
        if (style == "bar") {
            val slot = if (values.isEmpty()) 0f else plotWidth / values.size
            projection.points.forEachIndexed { index, point -> point?.let {
                fill.alpha = if (highlight == null || highlight == index) 255 else 100
                val center = (index + .5f) * slot
                val half = (slot * .35f).coerceAtLeast(0f)
                canvas.drawRect(center - half, minOf(it.y, projection.baselineY).toFloat(), center + half,
                    maxOf(it.y, projection.baselineY).toFloat(), fill)
            } }
            fill.alpha = 255
        } else {
            val segments = mutableListOf<List<RenderGeometry.Point>>()
            var current = mutableListOf<RenderGeometry.Point>()
            for (point in projection.points) {
                if (point == null) { if (current.isNotEmpty()) segments += current; current = mutableListOf() }
                else current += point
            }
            if (current.isNotEmpty()) segments += current
            for (segment in segments) {
                if (style == "area") {
                    path.reset(); path.moveTo(segment.first().x.toFloat(), projection.baselineY.toFloat())
                    segment.forEach { path.lineTo(it.x.toFloat(), it.y.toFloat()) }
                    path.lineTo(segment.last().x.toFloat(), projection.baselineY.toFloat()); path.close()
                    fill.alpha = 50; canvas.drawPath(path, fill); fill.alpha = 255
                }
                path.reset(); path.moveTo(segment.first().x.toFloat(), segment.first().y.toFloat())
                segment.drop(1).forEach { path.lineTo(it.x.toFloat(), it.y.toFloat()) }
                canvas.drawPath(path, stroke)
                if (segment.size == 1) canvas.drawCircle(segment[0].x.toFloat(), segment[0].y.toFloat(), 3 * dp, fill)
            }
            highlight?.let { projection.points.getOrNull(it) }?.let { canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), 6 * dp, fill) }
        }
        canvas.restore()
    }
}

private class DaylightComponent(context: Context, private val definition: JSONObject) : DrawingComponent(context) {
    private val painter = DaylightPainter()
    private var sun: JSONObject? = null
    private var wall = WallClock.now()
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        sun = Binding.lookup(snapshot, definition.getString("path")) as? JSONObject
        invalidate()
    }
    override fun tick(monotonic: Long, attention: Attention) {
        val next = WallClock.now()
        if (next / 60_000 != wall / 60_000) { wall = next; invalidate() }
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (wall < 1_577_836_800_000L) return
        painter.draw(canvas, width / 2f, height / 2f, (min(width, height) / 2f - 12 * dp).coerceAtLeast(0f), sun, wall, palette, dp)
    }
}

private class MoonComponent(context: Context, definition: JSONObject) : DrawingComponent(context) {
    private val source = definition.getString("path")
    private val hemisphere = Binding.compile(definition.optString("hemisphere", "north"))
    private var fraction: Double? = null
    private var waxing = true
    private var south = false
    private var percent = "—"
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val lit = Path()
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        val data = Binding.lookup(snapshot, source) as? JSONObject
        val phase = data?.optJSONObject("phase") ?: data
        fraction = (phase?.opt("illumination") as? Number)?.toDouble()?.takeIf { it.isFinite() && it in 0.0..1.0 }
        waxing = phase?.optBoolean("waxing", true) ?: true
        south = hemisphere.render(snapshot, variant, strings) == "south"
        percent = fraction?.let { NumberFormat.getPercentInstance(Locale.getDefault()).format(it) } ?: "—"
        contentDescription = percent
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = min(width * .45f, height * .36f)
        val cx = width / 2f; val cy = height * .41f
        fill.color = palette.divider; canvas.drawCircle(cx, cy, radius, fill)
        fraction?.let { illumination ->
            lit.reset()
            val right = waxing != south
            val terminator = 1 - 2 * illumination
            // Projected terminator ellipse; reflect horizontally in the southern hemisphere.
            for (step in 0..96) {
                val y = -1.0 + step / 48.0
                val extent = sqrt((1 - y * y).coerceAtLeast(0.0))
                val x = if (right) extent else -extent
                if (step == 0) lit.moveTo(cx + (x * radius).toFloat(), cy + (y * radius).toFloat())
                else lit.lineTo(cx + (x * radius).toFloat(), cy + (y * radius).toFloat())
            }
            for (step in 96 downTo 0) {
                val y = -1.0 + step / 48.0
                val extent = sqrt((1 - y * y).coerceAtLeast(0.0))
                val x = terminator * extent * if (right) 1 else -1
                lit.lineTo(cx + (x * radius).toFloat(), cy + (y * radius).toFloat())
            }
            lit.close(); fill.color = palette.primary; canvas.drawPath(lit, fill)
        }
        label.color = palette.secondary; label.textSize = TextScale.CAPTION * resources.displayMetrics.scaledDensity
        canvas.drawText(percent, cx, height * .93f - label.descent(), label)
    }
}

private class ListComponent(context: Context, private val definition: JSONObject, private val compact: Boolean, private val owner: String,
    private val images: ((JSONObject) -> RenderComponent?)?,
    private val tap: (String, Int?) -> Unit) : ListView(context), RenderComponent {
    override val view: View get() = this
    override val interactive: Boolean get() = true
    override val handlesTap: Boolean get() = true
    private val dp = resources.displayMetrics.density
    private var palette = Palette.DARK
    private var appliedPalette: Palette? = null
    private var snapshot = JSONObject()
    private var items = JSONArray()
    private var variant = ""
    private var strings: (String) -> String? = { null }
    private val rowDefinition = definition.getJSONObject("item")
    private fun template(key: String) = Binding.compile(rowDefinition.optString(key))
    private val hasImage = rowDefinition.optString("image").isNotEmpty()
    private val hasIcon = rowDefinition.optString("icon").isNotEmpty()
    private val hasSubtitle = rowDefinition.optString("subtitle").isNotEmpty()
    private val hasTrailing = rowDefinition.optString("trailing").isNotEmpty() && rowDefinition.optJSONObject("range") == null
    private val hasProgress = rowDefinition.has("progress")
    /** A range bar with its two labels ends the row; it replaces `trailing`. */
    private val rangeDefinition = rowDefinition.optJSONObject("range")
    private val hasRange = rangeDefinition != null
    private fun rangeNumber(key: String) = ScalarBinding(rangeDefinition?.opt(key))
    private val rangeFrom = rangeNumber("from"); private val rangeTo = rangeNumber("to")
    private val rangeMin = rangeNumber("min"); private val rangeMax = rangeNumber("max"); private val rangeNow = rangeNumber("now")
    private val rangeStart = if (rangeDefinition?.has("start") == true) Binding.compile(rangeDefinition.optString("start")) else null
    private val rangeEnd = if (rangeDefinition?.has("end") == true) Binding.compile(rangeDefinition.optString("end")) else null
    private val rangeNoteTemplate = if (rangeDefinition?.has("note") == true) Binding.compile(rangeDefinition.optString("note")) else null
    private val imageTemplate = if (hasImage) template("image") else null
    private val rowImageDef = if (hasImage) JSONObject().put("type", "image").put("fit", "contain").put("src", "{{thumbnail}}") else null
    private var rowsActive = false
    private val titleTemplate = template("title")
    private val subtitleTemplate = if (hasSubtitle) template("subtitle") else null
    private val trailingTemplate = if (hasTrailing) template("trailing") else null
    private val iconTemplate = if (hasIcon) template("icon") else null
    private val progress = if (hasProgress) ScalarBinding(rowDefinition.opt("progress")) else null
    private val maximum = if (hasProgress) ScalarBinding(rowDefinition.opt("max"), 1.0) else null
    /** The 1-based row marked as the one in use (the track playing); 0 marks none. */
    // Only numeric offsets survive removal of a page. Bound the cache across all plugin owners.
    private companion object {
        val bookmarks = object : LinkedHashMap<Pair<String,String>, Pair<Int,Int>>(16, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String,String>, Pair<Int,Int>>?) = size > 32
        }
    }
    private val scrollKey = definition.optString("scrollKey").takeIf(String::isNotBlank)?.let(Binding::compile)
    private var bookmark: Pair<String,String>? = null
    private fun savePosition() {
        val key = bookmark ?: return
        if (childCount > 0 && isShown) bookmarks[key] = firstVisiblePosition to getChildAt(0).top
    }
    override fun active(value: Boolean) {
        rowsActive = value
        if (!value) savePosition()
        for (i in 0 until childCount) (getChildAt(i) as? Row)?.showImage(value)
    }
    override fun onDetachedFromWindow() { savePosition(); super.onDetachedFromWindow() }
    private val current = ScalarBinding(definition.opt("current"))
    private var currentRow = 0
    private val rows = object : BaseAdapter() {
        override fun getCount() = items.length()
        override fun getItem(position: Int): Any = items.opt(position) ?: JSONObject.NULL
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? Row) ?: Row()
            row.bind((items.opt(position) as? JSONObject) ?: JSONObject().put("value", items.opt(position)),
                position + 1 == currentRow)
            return row
        }
    }
    init {
        divider = null; overScrollMode = OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false
        adapter = rows
        setOnItemClickListener { _, _, position, _ -> definition.optString("tap").takeIf { it.isNotBlank() }?.let { tap(it, position + 1) } }
    }
    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        val key = scrollKey?.render(snapshot, variant, strings)?.take(128)?.let { owner to it }
        val restore = key != bookmark
        if (restore) { savePosition(); bookmark = key }
        this.snapshot = snapshot; this.variant = variant; this.strings = strings
        items = ComponentData.array(definition.getString("items"), snapshot) ?: JSONArray()
        val marked = current.number(snapshot, variant, strings)?.toInt() ?: 0
        val moved = marked != currentRow
        currentRow = marked
        rows.notifyDataSetChanged()
        // The track in use scrolls into view when it changes, unless a finger is on the list.
        if (restore && key != null) {
            val position = bookmarks[key] ?: (0 to 0)
            setSelectionFromTop(position.first.coerceIn(0, (items.length()-1).coerceAtLeast(0)), position.second)
        }
        if (scrollKey == null && moved && marked in 1..items.length()) post { if (!isPressed) smoothScrollToPositionFromTop(marked - 1, height / 3, 250) }
    }
    override fun colors(value: Palette) {
        if (appliedPalette == value) return
        appliedPalette = value
        palette = value
        if (items.length() > 0) rows.notifyDataSetChanged()
    }
    private inner class Row : LinearLayout(context) {
        private var image: RenderComponent? = null
        private var imageSource = ""
        private val thumbnail: android.widget.FrameLayout? = if (hasIcon || hasImage) android.widget.FrameLayout(context) else null
        private val icon: IconView? = if (hasIcon) IconView(context) else null
        fun showImage(visible: Boolean) { image?.active(visible && isAttachedToWindow) }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); showImage(rowsActive) }
        override fun onDetachedFromWindow() { showImage(false); super.onDetachedFromWindow() }
        private val title = TextView(context).apply { textSize = TextScale.BODY; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false }
        private val subtitle: TextView? = if (hasSubtitle) TextView(context).apply { textSize = TextScale.CAPTION; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false } else null
        private val trailing: TextView? = if (hasTrailing) TextView(context).apply { textSize = TextScale.CAPTION; maxLines = 1; includeFontPadding = false; gravity = Gravity.END } else null
        private val mini: MiniBar? = if (hasProgress) MiniBar() else null
        private val rangeLow: TextView? = if (hasRange) rangeLabel(Gravity.END) else null
        private val rangeHigh: TextView? = if (hasRange) rangeLabel(Gravity.START) else null
        private val rangeBar: RangeBar? = if (hasRange) RangeBar() else null
        private val rangeNote: TextView? = if (hasRange && rangeNoteTemplate != null) TextView(context).apply {
            textSize = TextScale.CAPTION; maxLines = 1; includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL or Gravity.START
        } else null
        private fun rangeLabel(gravity: Int) = TextView(context).apply {
            textSize = TextScale.CAPTION; maxLines = 1; includeFontPadding = false; this.gravity = gravity or Gravity.CENTER_VERTICAL
            minWidth = (RANGE_LABEL * dp).toInt()
        }
        private inner class RangeBar : View(context) {
            var span: RenderGeometry.RangeSpan? = null
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                drawRange(canvas, paint, 0f, width.toFloat(), height / 2f, span, palette, dp, layoutDirection == LAYOUT_DIRECTION_RTL)
            }
        }
        private inner class MiniBar : View(context) {
            var fraction: Double? = null
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = Stroke.TRACK * dp }
            override fun onDraw(canvas: Canvas) {
                paint.color = palette.divider; canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, paint)
                fraction?.let { paint.color = palette.accent; canvas.drawLine(0f, height / 2f, (width * it).toFloat(), height / 2f, paint) }
            }
        }
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ((if (hasRange) RANGE_ROW else if (compact) 64f else 80f) * dp).toInt()
            setPadding((8 * dp).toInt(), ((if (hasRange) 4 else 8) * dp).toInt(), (8 * dp).toInt(), ((if (hasRange) 4 else 8) * dp).toInt())
            if (hasRange) buildRangeRow() else buildPlainRow()
        }
        /** One line: title (a column of its own, so the icons below each other line up), icon, note, then the low end, the bar and the high end. */
        private fun buildRangeRow() {
            addView(title, LayoutParams((RANGE_TITLE * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
            thumbnail?.let { box ->
                icon?.let { box.addView(it) }
                addView(box, LayoutParams((RANGE_ICON * dp).toInt(), (RANGE_ICON * dp).toInt()).apply { marginStart = (4 * dp).toInt() })
            }
            rangeNote?.let { addView(it, LayoutParams((RANGE_NOTE * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = (4 * dp).toInt() }) }
            addView(rangeLow!!, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = (4 * dp).toInt() })
            addView(rangeBar!!, LayoutParams(0, (RANGE_BAR_HEIGHT * dp).toInt(), 1f).apply { marginStart = (4 * dp).toInt(); marginEnd = (4 * dp).toInt() })
            addView(rangeHigh!!, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        private fun buildPlainRow() {
            thumbnail?.let { box ->
                icon?.let { box.addView(it) }
                addView(box, LayoutParams((48 * dp).toInt(), (48 * dp).toInt()).apply { marginEnd = (12 * dp).toInt() })
            }
            if (subtitle != null || mini != null) {
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(title)
                    subtitle?.let { addView(it) }
                    mini?.let { addView(it, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (10 * dp).toInt())) }
                }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            } else {
                addView(title, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            trailing?.let { addView(it, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = (12 * dp).toInt() }) }
        }
        private var highlight: GradientDrawable? = null
        fun bind(item: JSONObject, marked: Boolean) {
            val nextTitle = titleTemplate.render(snapshot, variant, strings, item)
            if (title.text.toString() != nextTitle) title.text = nextTitle
            subtitle?.let { sub ->
                val nextSub = subtitleTemplate!!.render(snapshot, variant, strings, item)
                if (sub.text.toString() != nextSub) sub.text = nextSub
                sub.visibility = if (nextSub.isEmpty()) GONE else VISIBLE
                sub.setTextColor(palette.secondary)
            }
            trailing?.let { tr ->
                val nextTr = trailingTemplate!!.render(snapshot, variant, strings, item)
                if (tr.text.toString() != nextTr) tr.text = nextTr
                tr.visibility = if (nextTr.isEmpty()) GONE else VISIBLE
                tr.setTextColor(palette.secondary)
            }
            val iconName = icon?.let { iv ->
                val n = iconTemplate!!.render(snapshot, variant, strings, item)
                iv.name = n
                iv.palette = palette
                n
            }.orEmpty()
            val src = imageTemplate?.render(snapshot, variant, strings, item).orEmpty()
            if (hasImage && src != imageSource) {
                showImage(false)
                image?.let { thumbnail?.removeView(it.view) }
                imageSource = src
                image = if (src.isBlank()) null else images?.invoke(rowImageDef!!)
                image?.let { picture ->
                    thumbnail?.addView(picture.view)
                    picture.bind(JSONObject().put("thumbnail", src), variant, strings)
                    picture.colors(palette)
                    showImage(rowsActive)
                }
            }
            thumbnail?.visibility = if (src.isEmpty() && iconName.isEmpty()) GONE else VISIBLE
            if (hasRange) {
                rangeBar!!.span = RenderGeometry.range(rangeFrom.number(snapshot, variant, strings, item), rangeTo.number(snapshot, variant, strings, item),
                    rangeMin.number(snapshot, variant, strings, item), rangeMax.number(snapshot, variant, strings, item), rangeNow.number(snapshot, variant, strings, item))
                rangeBar.invalidate()
                val low = rangeStart?.render(snapshot, variant, strings, item).orEmpty()
                val high = rangeEnd?.render(snapshot, variant, strings, item).orEmpty()
                if (rangeLow!!.text.toString() != low) rangeLow.text = low
                if (rangeHigh!!.text.toString() != high) rangeHigh.text = high
                val note = rangeNoteTemplate?.render(snapshot, variant, strings, item).orEmpty()
                rangeNote?.let {
                    if (it.text.toString() != note) it.text = note
                    it.setTextColor(palette.accentText)
                }
                // The words the row does not show (the day's weather) are still what a screen reader says.
                val spoken = subtitleTemplate?.render(snapshot, variant, strings, item).orEmpty()
                // The note (a chance of rain) is part of that sentence when there is one; it is said by itself only when there is not.
                contentDescription = listOf(nextTitle, spoken.ifEmpty { note }, low, high).filter { it.isNotEmpty() }.joinToString(", ")
                // The low end is the quieter one, as the day's high is what people look for first.
                rangeLow.setTextColor(palette.secondary); rangeHigh.setTextColor(palette.primary)
            }
            mini?.let { bar ->
                bar.fraction = RenderGeometry.progress(progress!!.number(snapshot, variant, strings, item), maximum!!.number(snapshot, variant, strings, item))
                bar.invalidate()
            }
            title.setTextColor(if (marked) palette.accentText else palette.primary)
            val desiredFace = if (marked) PageTypefaces.medium else PageTypefaces.regular
            if (title.typeface !== desiredFace) title.typeface = desiredFace
            if (marked) {
                val bg = highlight ?: GradientDrawable().apply { cornerRadius = (if (compact) 8 else 14) * dp }.also { highlight = it }
                bg.setColor(palette.surface)
                if (background !== bg) background = bg
            } else if (background != null) {
                background = null
            }
        }
    }
}
