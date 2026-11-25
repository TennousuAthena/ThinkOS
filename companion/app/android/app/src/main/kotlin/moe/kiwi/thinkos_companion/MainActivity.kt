package moe.kiwi.thinkos_companion

import android.app.Activity
import android.content.Intent
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlin.concurrent.thread

class MainActivity : FlutterActivity() {
    private data class Export(val bytes: ByteArray, val reply: MethodChannel.Result)
    private var pending: Export? = null
    private var channel: MethodChannel? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "thinkos/management-files").apply {
            setMethodCallHandler { call, reply ->
                if (call.method != "saveJson") {
                    reply.notImplemented()
                    return@setMethodCallHandler
                }
                val name = call.argument<String>("name")
                val bytes = call.argument<ByteArray>("bytes")
                if (name !in exportNames || bytes == null || bytes.size > 1024 * 1024) {
                    reply.error("invalid_export", "无法导出文件", null)
                    return@setMethodCallHandler
                }
                if (pending != null) {
                    reply.error("busy", "正在导出文件", null)
                    return@setMethodCallHandler
                }
                pending = Export(bytes, reply)
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, name)
                }
                try {
                    startActivityForResult(intent, exportRequest)
                } catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    reply.error("unavailable", "无法打开文件选择器", null)
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != exportRequest) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val export = pending ?: return
        pending = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            export.reply.success(false)
            return
        }
        thread(name = "ThinkOS-Companion-Export") {
            val saved = runCatching {
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(export.bytes) }
            }.isSuccess
            runOnUiThread {
                if (saved) export.reply.success(true) else export.reply.error("write", "无法保存文件", null)
            }
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        channel?.setMethodCallHandler(null)
        channel = null
        pending?.reply?.success(false)
        pending = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    private companion object {
        const val exportRequest = 0x4c34
        val exportNames = setOf("thinkos-backup.json", "thinkos-diagnostics.json")
    }
}
