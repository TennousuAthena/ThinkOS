package moe.kiwi.thinkos.link

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import moe.kiwi.thinkos.R

internal class LinkPairingDialog(private val activity: Activity, private val host: LinkHost) {
    private val main = Handler(Looper.getMainLooper())
    private val density = activity.resources.displayMetrics.density
    private val image = ImageView(activity)
    private val code = TextView(activity).apply { textSize = 32f; gravity = Gravity.CENTER }
    private val countdown = TextView(activity).apply { textSize = 18f; gravity = Gravity.CENTER }
    private var seen: LinkHost.Window? = null
    private var submitted: String? = null
    private var finished = false
    private val panel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        val size = (192*density).toInt()
        addView(image, size, size); addView(code); addView(countdown)
    }
    private val dialog = AlertDialog.Builder(activity).setView(panel)
        .setPositiveButton(R.string.link_pair, null).setNegativeButton(R.string.link_cancel, null).create()

    fun show() {
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            main.removeCallbacksAndMessages(null)
            if (!finished) host.decide(seen?.pairingId, false)
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dismiss() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            visibility = View.GONE
            setOnClickListener {
                val id = seen?.takeIf { it.code != null }?.pairingId ?: return@setOnClickListener
                submitted = id; isEnabled = false; host.decide(id, true)
            }
        }
        refresh()
    }

    fun dismiss() { dialog.dismiss() }

    private fun refresh() { host.window { current ->
        if (!dialog.isShowing) return@window
        if (current == null) { finished = true; dialog.dismiss(); return@window }
        dialog.setTitle(current.name)
        if (seen?.uri != current.uri) {
            val matrix = QRCodeWriter().encode(current.uri, BarcodeFormat.QR_CODE, 320, 320)
            val pixels = IntArray(matrix.width * matrix.height) { index ->
                if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
            }
            image.setImageBitmap(Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888))
        }
        seen = current
        code.text = current.code ?: ""
        image.visibility = if (current.code == null) View.VISIBLE else View.GONE
        code.visibility = if (current.code != null) View.VISIBLE else View.GONE
        val seconds = (current.remainingMs+999)/1000
        countdown.text = String.format(java.util.Locale.ROOT, "%d:%02d", seconds/60, seconds%60)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            visibility = if (current.code != null) View.VISIBLE else View.GONE
            isEnabled = submitted == null || submitted != current.pairingId
        }
        main.postDelayed(::refresh, 250)
    } }
}
