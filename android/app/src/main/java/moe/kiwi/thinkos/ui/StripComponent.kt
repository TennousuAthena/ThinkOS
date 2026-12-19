package moe.kiwi.thinkos.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * A fixed row of equal cells that does not scroll. In the `stack` style a cell is a title on top, an icon, a value and a short
 * caption (an hour, its weather and its temperature); a title or caption that the item does not declare has no row at all. In the
 * `inline` style a cell is an icon beside its value, for readings that an icon names better than a word, and its `label` is what
 * a screen reader says. It does not scroll on purpose: a page is turned by a horizontal swipe, and a row that took that swipe
 * would fight the page. At most [MAX_CELLS] cells; the rest of the array is ignored. The cell named by `current` is the
 * emphasised one (the hour that is now). Nothing in it is interactive.
 */
internal class StripComponent(context: Context, private val definition: JSONObject) : LinearLayout(context), RenderComponent {
    override val view: View get() = this
    /** The height is the cells' own; a strip never stretches to fill a page. */
    override val defaultWeight: Double get() = 0.0
    private val dp = resources.displayMetrics.density
    private var palette = Palette.DARK
    private val item = definition.getJSONObject("item")
    private val inline = definition.optString("style") == "inline"
    private val titleTemplate = if (!inline && item.has("title")) Binding.compile(item.optString("title")) else null
    private val labelTemplate = if (item.has("label")) Binding.compile(item.optString("label")) else null
    private val iconTemplate = if (item.has("icon")) Binding.compile(item.optString("icon")) else null
    private val valueTemplate = if (item.has("value")) Binding.compile(item.optString("value")) else null
    private val captionTemplate = if (!inline && item.has("caption")) Binding.compile(item.optString("caption")) else null
    private val current = ScalarBinding(definition.opt("current"))
    private var items = JSONArray()
    private var snapshot = JSONObject()
    private var variant = ""
    private var strings: (String) -> String? = { null }

    init {
        orientation = HORIZONTAL
    }

    override fun bind(snapshot: JSONObject, variant: String, strings: (String) -> String?) {
        this.snapshot = snapshot; this.variant = variant; this.strings = strings
        items = ComponentData.array(definition.getString("items"), snapshot) ?: JSONArray()
        val count = minOf(items.length(), MAX_CELLS)
        while (childCount > count) removeViewAt(childCount - 1)
        while (childCount < count) addView(Cell(), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // Readings differ in length ("13°", "10 km/h"): equal cells would cut the longest one in a narrow column, so an inline
        // cell takes a share of the row in proportion to what it has to say.
        if (inline) for (index in 0 until count) {
            val cell = getChildAt(index) as Cell
            val params = cell.layoutParams as LayoutParams
            val share = cell.naturalWidth(items.optJSONObject(index) ?: JSONObject().put("value", items.opt(index)))
            if (params.weight != share) { params.weight = share; cell.layoutParams = params }
        }
        val marked = current.number(snapshot, variant, strings)?.toInt() ?: 0
        for (index in 0 until count) {
            (getChildAt(index) as Cell).bind(items.optJSONObject(index) ?: JSONObject().put("value", items.opt(index)), index + 1 == marked)
        }
    }

    override fun colors(value: Palette) {
        if (palette == value) return
        palette = value
        if (childCount > 0) bind(snapshot, variant, strings)
    }

    private inner class Cell : LinearLayout(context) {
        private val title: TextView? = if (titleTemplate != null) text(TextScale.CAPTION) else null
        private val icon = IconView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        private val value = text(TextScale.BODY)
        // Kept (invisible, not gone) when empty so the cells stay level with each other.
        private val caption: TextView? = if (captionTemplate != null) text(TextScale.CAPTION) else null

        private fun text(size: Float) = TextView(context).apply {
            textSize = size; includeFontPadding = false; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            if (inline) {
                orientation = HORIZONTAL; gravity = Gravity.CENTER
                setPadding((2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt())
                addView(icon, LayoutParams((INLINE_ICON * dp).toInt(), (INLINE_ICON * dp).toInt()).apply { marginEnd = (INLINE_GAP * dp).toInt() })
                value.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                addView(value, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            } else {
                orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt())
                title?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
                addView(icon, LayoutParams((ICON * dp).toInt(), (ICON * dp).toInt()).apply {
                    topMargin = ((if (title != null) 8 else 0) * dp).toInt(); bottomMargin = (8 * dp).toInt()
                })
                addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                caption?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = (4 * dp).toInt() }) }
            }
        }

        /** What the icon and the value need side by side, in pixels; the weight an inline cell asks for. */
        fun naturalWidth(row: JSONObject): Float {
            val text = valueTemplate?.render(snapshot, variant, strings, row).orEmpty()
            return (INLINE_ICON + INLINE_GAP) * dp + value.paint.measureText(text) + 4 * dp
        }

        fun bind(row: JSONObject, marked: Boolean) {
            val nextTitle = titleTemplate?.render(snapshot, variant, strings, row).orEmpty()
            val nextValue = valueTemplate?.render(snapshot, variant, strings, row).orEmpty()
            val nextCaption = captionTemplate?.render(snapshot, variant, strings, row).orEmpty()
            val nextIcon = iconTemplate?.render(snapshot, variant, strings, row).orEmpty()
            val nextLabel = labelTemplate?.render(snapshot, variant, strings, row).orEmpty()
            title?.let { if (it.text.toString() != nextTitle) it.text = nextTitle }
            if (value.text.toString() != nextValue) value.text = nextValue
            caption?.let {
                if (it.text.toString() != nextCaption) it.text = nextCaption
                it.visibility = if (nextCaption.isEmpty()) INVISIBLE else VISIBLE
            }
            icon.name = nextIcon; icon.palette = palette
            icon.visibility = if (nextIcon.isEmpty()) INVISIBLE else VISIBLE
            title?.setTextColor(if (marked) palette.accentText else palette.secondary)
            value.setTextColor(palette.primary)
            caption?.setTextColor(palette.accentText)
            val face = if (marked) PageTypefaces.medium else PageTypefaces.regular
            title?.let { if (it.typeface !== face) it.typeface = face }
            if (value.typeface !== face) value.typeface = face
            // An icon-only cell is named by its label; a cell with words is read as it is written.
            contentDescription = if (nextLabel.isNotEmpty()) nextLabel
                else listOf(nextTitle, nextValue, nextCaption).filter { it.isNotEmpty() }.joinToString(", ")
        }
    }

    private companion object {
        const val MAX_CELLS = 12
        const val ICON = 32f
        const val INLINE_ICON = 28f
        const val INLINE_GAP = 8f
    }
}
