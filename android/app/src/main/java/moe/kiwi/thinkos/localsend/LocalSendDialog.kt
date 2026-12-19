package moe.kiwi.thinkos.localsend

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import moe.kiwi.thinkos.R
import moe.kiwi.thinkos.ui.NativeTouchGate
import moe.kiwi.thinkos.ui.Palette
import moe.kiwi.thinkos.ui.TextScale
import java.util.Locale

private fun windowTheme(palette: Palette): Int =
    if (palette == Palette.LIGHT) android.R.style.Theme_Material_Light_NoActionBar else android.R.style.Theme_Material_NoActionBar

/**
 * The question and then the progress of one LocalSend transfer, drawn the way the OS draws its other native windows: a full
 * screen of the theme's own background, the four text sizes, no shadow, no border, no dimming. It is a native window on purpose:
 * the answer has to come from a real touch on this screen (the same one-use touch credit as plugin installs), never from the
 * network or a plugin, and a touch through another window does not count.
 *
 * Question: who sends, how many files and how large, the files by name (the name each will be saved under), and a thin bar that
 * runs down while the question is open. Transfer: a large percentage, the file being written, and Cancel.
 */
internal class LocalSendDialog(private val activity: Activity, private val host: LocalSendHost, private val palette: Palette) :
    Dialog(activity, windowTheme(palette)) {
    // The same window theme and immersive chrome as `ui/NativeDialogs.kt` of the main line (`fullscreenDialogTheme`,
    // `configureImmersiveFullscreen`), kept here so this feature builds on the Link branch before it has caught up with main.
    @Suppress("DEPRECATION")
    private fun immersiveFullscreen() {
        window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val density = activity.resources.displayMetrics.density
    private fun px(value: Int) = (value * density + .5f).toInt()
    private fun lp(width: Int, height: Int, weight: Float = 0f) = LinearLayout.LayoutParams(width, height, weight)
    private val gate = NativeTouchGate()
    private val onAccent = if (palette == Palette.LIGHT) Color.WHITE else palette.bg
    private var asking = true
    private var running = false
    private var built = false
    /** A touch that lands in the first instant after the question appears belongs to whatever was on screen before. */
    private var armedAt = 0L

    private fun label(size: Float, color: Int = palette.primary, tabular: Boolean = false) = TextView(activity).apply {
        textSize = size; setTextColor(color); includeFontPadding = false
        if (tabular) fontFeatureSettings = "tnum"
    }
    private fun fill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = px(radius).toFloat() }
    private fun pressable(color: Int, radius: Int) =
        RippleDrawable(ColorStateList.valueOf(Palette.mix(color, palette.primary, .2f)), fill(color, radius), fill(Color.WHITE, radius))
    private fun button(color: Int, text: Int) = label(TextScale.BODY, text).apply {
        gravity = Gravity.CENTER; minHeight = px(64); background = pressable(color, 16); isClickable = true; filterTouchesWhenObscured = true
    }

    private val title = label(TextScale.TITLE).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val count = label(TextScale.BODY)
    private val total = label(TextScale.BODY, palette.secondary, true)
    private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val skipped = label(TextScale.CAPTION, palette.warnText)
    private val askGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val percent = label(TextScale.DISPLAY, tabular = true)
    private val runBar = Bar(palette.surface, palette.accent)
    private val current = label(TextScale.BODY).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
    private val detail = label(TextScale.CAPTION, palette.secondary, true)
    private val runGroup = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val countdown = Bar(palette.surface, palette.accent)
    private val decline = button(palette.surface, palette.primary)
    private val accept = button(palette.accent, onAccent)

    init {
        setOnShowListener { armedAt = SystemClock.elapsedRealtime() + ARM_MILLIS; refresh() }
        setOnDismissListener {
            main.removeCallbacksAndMessages(null)
            gate.cancel()
            // A question that leaves the screen unanswered is a no; a transfer that is already running carries on.
            if (asking) host.answer(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        immersiveFullscreen()
        setCancelable(false)
        setCanceledOnTouchOutside(false)

        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(24), px(24), px(24), px(24)) }
        content.addView(title, lp(-1, -2))
        val summary = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        summary.addView(count, lp(0, -2, 1f))
        summary.addView(total, lp(-2, -2).apply { marginStart = px(16) })
        askGroup.addView(summary, lp(-1, -2).apply { topMargin = px(12) })
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; background = fill(palette.surface, 16); setPadding(px(16), px(8), px(16), px(8))
        }
        card.addView(rows, lp(-1, -2))
        askGroup.addView(card, lp(-1, -2).apply { topMargin = px(24) })
        askGroup.addView(skipped, lp(-1, -2).apply { topMargin = px(12) })
        content.addView(askGroup, lp(-1, -2))
        runGroup.addView(percent, lp(-2, -2).apply { topMargin = px(32) })
        runGroup.addView(runBar, lp(-1, px(4)).apply { topMargin = px(16) })
        runGroup.addView(current, lp(-1, -2).apply { topMargin = px(24) })
        runGroup.addView(detail, lp(-1, -2).apply { topMargin = px(8) })
        content.addView(runGroup, lp(-1, -2))

        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(palette.bg) }
        root.addView(ScrollView(activity).apply { isFillViewport = true; addView(content) }, lp(-1, 0, 1f))
        root.addView(countdown, lp(-1, px(4)).apply { marginStart = px(24); marginEnd = px(24); bottomMargin = px(16) })
        val actions = LinearLayout(activity).apply { setPadding(px(24), 0, px(24), px(24)) }
        actions.addView(decline, lp(0, -2, 1f))
        actions.addView(accept, lp(0, -2, 1f).apply { marginStart = px(12) })
        root.addView(actions, lp(-1, -2))
        setContentView(root)

        decline.setOnClickListener { if (asking) answer(false) else host.abort() }
        bindAccept()
    }

    /** Accepting needs a fresh, unobscured release of a finger on the touch screen: no click callback, accessibility call or injected event counts. */
    private fun bindAccept() {
        accept.setOnTouchListener { view, event ->
            val now = SystemClock.elapsedRealtime()
            val eligible = asking && now >= armedAt && view.isShown && view.hasWindowFocus() &&
                event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && event.pointerCount == 1 &&
                event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED == 0
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> gate.down(now, eligible)
                MotionEvent.ACTION_UP -> gate.up(now, eligible, event.x >= 0 && event.y >= 0 && event.x < view.width && event.y < view.height)
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> gate.cancel()
                else -> if (!eligible) gate.cancel()
            }
            false
        }
        accept.setOnClickListener {
            if (asking && gate.consume(SystemClock.elapsedRealtime(), accept.isShown && accept.hasWindowFocus() && isShowing)) {
                asking = false
                host.answer(true)
            }
        }
    }

    /** Leaving the question by the back gesture is a no; during a transfer it does nothing (Cancel is a button). */
    override fun onBackPressed() { if (asking) answer(false) }

    private fun answer(accepted: Boolean) {
        asking = false
        host.answer(accepted)
        dismiss()
    }

    private fun refresh() {
        if (!isShowing) return
        val state = host.state()
        val prompt = state.prompt
        val transfer = state.transfer
        when {
            transfer != null -> showTransfer(transfer)
            prompt != null && asking -> showQuestion(prompt)
            // The answer is on its way to the sender: nothing to change until the session appears (or the request ends).
            prompt != null -> Unit
            else -> { dismiss(); return }
        }
        main.postDelayed(::refresh, REFRESH_MILLIS)
    }

    private fun row(file: LocalSendHost.FileRow) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL; minimumHeight = px(48)
        addView(label(TextScale.BODY).apply { text = file.name; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, lp(0, -2, 1f))
        addView(label(TextScale.CAPTION, palette.secondary, true).apply { text = LocalSendSize.format(file.size) }, lp(-2, -2).apply { marginStart = px(16) })
    }

    private fun showQuestion(prompt: LocalSendHost.PromptView) {
        if (!built) {
            built = true
            title.text = prompt.alias
            count.text = activity.getString(R.string.localsend_count, prompt.files.size.toString())
            total.text = LocalSendSize.format(prompt.bytes)
            for (file in prompt.files.take(MAX_ROWS)) rows.addView(row(file), lp(-1, -2))
            if (prompt.files.size > MAX_ROWS) rows.addView(
                label(TextScale.CAPTION, palette.secondary).apply {
                    text = activity.getString(R.string.localsend_more, (prompt.files.size - MAX_ROWS).toString()); setPadding(0, px(8), 0, px(8))
                }, lp(-1, -2))
            skipped.visibility = if (prompt.skipped > 0) View.VISIBLE else View.GONE
            if (prompt.skipped > 0) skipped.text = activity.getString(R.string.localsend_skipped, prompt.skipped.toString())
            decline.setText(R.string.localsend_decline)
            accept.setText(R.string.localsend_accept)
        }
        countdown.fraction = prompt.remainingMillis.toFloat() / prompt.totalMillis.coerceAtLeast(1)
    }

    private fun showTransfer(transfer: LocalSendHost.TransferView) {
        asking = false
        if (!running) {
            running = true
            title.text = transfer.alias
            askGroup.visibility = View.GONE
            runGroup.visibility = View.VISIBLE
            countdown.visibility = View.GONE
            accept.visibility = View.GONE
            decline.setText(R.string.localsend_cancel)
        }
        val done = if (transfer.total > 0) (transfer.received.coerceAtMost(transfer.total) * 100 / transfer.total).toInt() else 0
        percent.text = String.format(Locale.ROOT, "%d%%", done)
        runBar.fraction = if (transfer.total > 0) transfer.received.toFloat() / transfer.total else 0f
        current.text = transfer.current.orEmpty()
        val sizes = LocalSendSize.progress(transfer.received, transfer.total)
        detail.text = if (transfer.files > 1) minOf(transfer.done + 1, transfer.files).toString() + "/" + transfer.files + "  " + sizes else sizes
    }

    /** A 4 dp bar: [fraction] of the width filled with [fill] on a [track]. Mirrored for right-to-left languages. */
    private inner class Bar(private val track: Int, private val fill: Int) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        var fraction = 1f
            set(value) { val next = value.coerceIn(0f, 1f); if (next != field) { field = next; invalidate() } }
        override fun onDraw(canvas: Canvas) {
            val radius = height / 2f
            paint.color = track
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRoundRect(rect, radius, radius, paint)
            if (fraction <= 0f) return
            paint.color = fill
            if (layoutDirection == LAYOUT_DIRECTION_RTL) rect.set(width * (1f - fraction), 0f, width.toFloat(), height.toFloat())
            else rect.set(0f, 0f, width * fraction, height.toFloat())
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    private companion object {
        const val MAX_ROWS = 5
        const val REFRESH_MILLIS = 250L
        const val ARM_MILLIS = 700L
    }
}
