package moe.kiwi.thinkos.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import moe.kiwi.thinkos.R
import moe.kiwi.thinkos.core.Theme

/**
 * Asked once, before a person first turns sleep on: what it is for and how to get out of it. A view of ours rather than
 * a system dialog, so the night theme's red filter covers it and nothing bright appears in a dark room.
 */
internal class SleepIntroView(context: Context, theme: Theme, confirm: () -> Unit, cancel: () -> Unit) : LinearLayout(context) {
    init {
        val palette = Palette.forTheme(theme)
        val dp = resources.displayMetrics.density
        fun px(value: Int) = (value * dp).toInt()
        fun line(value: Int, size: Float, color: Int) = TextView(context).apply {
            setText(value); textSize = size; setTextColor(color); gravity = Gravity.CENTER
        }
        fun button(value: Int, action: () -> Unit) = line(value, TextScale.BODY, palette.accentText).apply {
            isClickable = true; isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf((palette.accent and 0x00ffffff) or 0x26000000), null, ColorDrawable(Color.BLACK))
            setOnClickListener { action() }
        }
        fun wide(below: Int = 0) = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = px(below) }

        orientation = VERTICAL; isClickable = true
        setBackgroundColor(palette.bg)
        setPadding(px(16), px(8), px(16), px(8))
        if (theme == Theme.NIGHT) setLayerType(LAYER_TYPE_HARDWARE, ThinkStage.fullNightPaint())
        addView(LinearLayout(context).apply {
            orientation = VERTICAL; gravity = Gravity.CENTER
            addView(line(R.string.sleep_intro_title, TextScale.TITLE, palette.primary), wide(24))
            addView(line(R.string.sleep_intro_purpose, TextScale.BODY, palette.primary), wide(12))
            addView(line(R.string.sleep_intro_exit, TextScale.BODY, palette.primary), wide())
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(LinearLayout(context).apply {
            addView(button(android.R.string.cancel, cancel), LayoutParams(0, px(56), 1f))
            addView(button(R.string.sleep_intro_confirm, confirm), LayoutParams(0, px(56), 1f))
        }, wide())
    }
}
