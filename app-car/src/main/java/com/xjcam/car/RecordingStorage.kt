package com.xjcam.car

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * Resolves app-owned recording folders without launching the system document picker.
 *
 * The removable-volume folder is under Android/data/<package>/files/Movies/XJCam,
 * so the app can create it automatically without broad storage permissions.
 */
internal object RecordingStorage {
    private const val DIRECTORY_NAME = "XJCam"

    fun resolve(context: Context, mode: String, create: Boolean): File? {
        val base = if (mode == SettingsActivity.STORAGE_USB) {
            findMountedUsbMoviesDirectory(context)
        } else {
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: File(context.filesDir, "Movies")
        } ?: return null

        val target = File(base, DIRECTORY_NAME)
        if (target.exists() && !target.isDirectory) return null
        if (create && !target.exists() && !target.mkdirs()) return null
        if (create && (!target.isDirectory || !target.canWrite())) return null
        return target
    }

    fun findMountedUsbMoviesDirectory(context: Context): File? {
        val candidates = context.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        for (candidate in candidates) {
            if (candidate == null) continue
            val mountedRemovable = runCatching {
                Environment.isExternalStorageRemovable(candidate) &&
                    Environment.getExternalStorageState(candidate) == Environment.MEDIA_MOUNTED
            }.getOrDefault(false)
            if (!mountedRemovable) continue

            // Some head units return the app-specific USB path before creating it.
            // Create that path now, after confirming the volume is mounted.
            val usable = runCatching {
                if (!candidate.exists()) candidate.mkdirs()
                candidate.isDirectory && candidate.canWrite()
            }.getOrDefault(false)
            if (usable) return candidate
        }
        return null
    }
}
