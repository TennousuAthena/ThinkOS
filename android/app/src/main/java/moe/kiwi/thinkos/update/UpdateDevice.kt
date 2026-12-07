package moe.kiwi.thinkos.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Match the signed catalog's hardware target, not a generic Android build target. */
internal object UpdateDevice {
    val catalogName: String?
        get() = catalogName(Build.DEVICE, Build.BOARD, Build.VERSION.INCREMENTAL,
            Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.asList())

    fun catalogName(device: String, board: String, incremental: String, sdk: Int, abis: List<String>): String? = when {
        device == "starfire" -> "starfire"
        device == "msm8953_64" && board == "msm8953" && sdk == 27 &&
            incremental == "SPARROWPRC_USRD_S00147_1809060125_Q_" &&
            abis.firstOrNull() == "arm64-v8a" && "armeabi-v7a" in abis -> "sparrowprc"
        else -> null
    }

    @Suppress("DEPRECATION")
    fun installed(context: Context): UpdateCatalog.Device {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        val signer = requireNotNull(info.signatures).single()
        return UpdateCatalog.Device(catalogName, Build.VERSION.SDK_INT, info.versionCode,
            UpdateCatalog.sha256(signer.toByteArray()))
    }
}
