package moe.kiwi.thinkos.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment

/**
 * The three media libraries and where they live on this device. Everything that puts files into them (the companion's
 * transfers, LocalSend) goes through the same roots, so a folder can never mean two things.
 */
internal fun linkMediaPaths(app: Context): LinkMediaPaths = LinkMediaPaths({ id -> when (id) {
    "pictures" -> app.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: throw LinkFault(503, "unavailable")
    "music" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
    "movies" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
    else -> throw LinkFault(404, "not_found")
} }, { it == "pictures" || app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED })
