package moe.kiwi.thinkos.ui

import android.content.Context
import android.graphics.drawable.Drawable

/**
 * The icons that come from Iconfont (`assets/icons`, `tools/gen_glyphs.py`): white vector drawables that take whatever colour a
 * view tints them. They are drawn at the size they are shown at, never scaled down from a bitmap, so their edges stay sharp.
 */
internal object Glyphs {
    val names: Set<String> get() = GlyphResources.ids.keys

    private val states = HashMap<Int, Drawable.ConstantState>(64)

    fun has(name: String): Boolean = name in GlyphResources.ids

    /** A drawable of its own: tint and bounds belong to the drawable, so views must not share one. Null for a name that is not one of these. */
    fun drawable(context: Context, name: String): Drawable? {
        val id = GlyphResources.ids[name] ?: return null
        val cached = synchronized(states) { states[id] }
        if (cached != null) return cached.newDrawable(context.resources).mutate()
        val created = context.getDrawable(id) ?: return null
        created.constantState?.let { state -> synchronized(states) { states[id] = state } }
        return created.mutate()
    }
}
