package com.xjcam.car

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File
import java.util.Locale

internal object RecordingStorage {
    const val GIB = 1024L * 1024L * 1024L
    private val segmentName = Regex("\\d{8}_\\d{6}_panoramic\\.mp4")
    data class Snapshot(
        val label: String, val root: File?, val directory: File?, val uuid: String?,
        val total: Long, val free: Long, val used: Long, val error: String? = null
    ) {
        val maxQuotaGb: Int get() = (total / GIB).coerceIn(1L, 2000L).toInt()
    }
    data class QuotaResult(val success: Boolean, val deleted: Int, val reason: String? = null)

    fun inspect(context: Context, usb: Boolean, create: Boolean): Snapshot =
        if (usb) inspectUsb(context, create) else inspectInternal(context, create)

    private fun inspectInternal(context: Context, create: Boolean): Snapshot {
        val root = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "Movies")
        val dir = File(root, "XJCam")
        val error = ensureDirectory(dir, create)
        return Snapshot("内部存储", root, if (error == null) dir else null, null,
            root.totalSpace, root.usableSpace, if (dir.isDirectory) recordingBytes(dir) else 0L, error)
    }

    private fun inspectUsb(context: Context, create: Boolean): Snapshot {
        val manager = context.getSystemService(StorageManager::class.java)
            ?: return Snapshot("U盘", null, null, null, 0, 0, 0, "StorageManager不可用")
        val volumes = runCatching { manager.storageVolumes }.getOrNull().orEmpty()
        val wanted = context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(SettingsActivity.KEY_USB_UUID, null)
        val mounted = volumes.filter { v -> runCatching {
            v.isRemovable && !v.isPrimary && v.state.equals(Environment.MEDIA_MOUNTED, true)
        }.getOrDefault(false) }
        val volume = mounted.firstOrNull { it.uuid == wanted } ?: mounted.firstOrNull()
            ?: return Snapshot("U盘", null, null, null, 0, 0, 0, "未检测到已挂载的U盘")
        val root = getRoot(context, manager, volume)
            ?: return Snapshot("U盘", null, null, volume.uuid, 0, 0, 0, "无法取得U盘根目录")
        val label = runCatching { volume.getDescription(context) }.getOrDefault("U盘")
        val dir = File(root, "XJCam")
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            return Snapshot(label, root, null, volume.uuid, root.totalSpace, root.usableSpace,
                if (dir.isDirectory) recordingBytes(dir) else 0L,
                "需要授予所有文件访问权限，才能直接写入U盘根目录 /XJCam")
        }
        val error = ensureDirectory(dir, create)
        return Snapshot(label, root, if (error == null) dir else null, volume.uuid,
            root.totalSpace, root.usableSpace, if (dir.isDirectory) recordingBytes(dir) else 0L, error)
    }

    private fun getRoot(context: Context, manager: StorageManager, volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { volume.directory }.getOrNull()?.let { return it }
        }
        val candidates = runCatching { context.getExternalFilesDirs(null).orEmpty() }.getOrDefault(emptyArray())
        for (candidate in candidates) {
            if (candidate == null) continue
            val same = runCatching {
                manager.getStorageVolume(candidate)?.uuid == volume.uuid && Environment.isExternalStorageRemovable(candidate)
            }.getOrDefault(false)
            if (same) return rootFromAppPath(candidate)
        }
        return candidates.firstOrNull { it != null &&
            runCatching { Environment.isExternalStorageRemovable(it) && Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }
                .getOrDefault(false)
        }?.let { rootFromAppPath(it) }
    }

    private fun rootFromAppPath(file: File): File? {
        val path = file.absolutePath
        val index = path.indexOf("/Android/data/")
        if (index > 0) return File(path.substring(0, index))
        return file.parentFile?.parentFile?.parentFile?.parentFile
    }

    private fun ensureDirectory(dir: File, create: Boolean): String? {
        if (dir.exists()) {
            if (!dir.isDirectory) return "根目录中的XJCam已存在，但不是文件夹"
            if (!dir.canWrite()) return "XJCam文件夹不可写"
            return null
        }
        if (!create) return "XJCam文件夹尚不存在"
        return if (dir.mkdir()) null else "无法创建根目录下的XJCam文件夹"
    }

    fun makeRoom(dir: File, quotaBytes: Long, neededBytes: Long, protected: File? = null,
                 minimumFree: Long = 96L * 1024L * 1024L): QuotaResult {
        val files = recordingFiles(dir)
        var used = files.sumOf { it.length() }
        var deleted = 0
        val protectedPath = protected?.absolutePath
        val candidates = files.filter { it.absolutePath != protectedPath && !isLocked(it) }
            .sortedBy { it.name }.toMutableList()
        fun enough() = used + neededBytes <= quotaBytes && dir.usableSpace >= neededBytes + minimumFree
        while (!enough() && candidates.isNotEmpty()) {
            val old = candidates.removeAt(0)
            val size = old.length()
            if (old.delete()) {
                used = (used - size).coerceAtLeast(0L)
                deleted++
            }
        }
        return QuotaResult(enough(), deleted,
            if (enough()) null else "录像上限或U盘剩余空间不足，没有可删除的旧录像")
    }

    fun recordingBytes(dir: File): Long = recordingFiles(dir).sumOf { it.length() }
    private fun recordingFiles(dir: File) = dir.listFiles()?.filter { it.isFile && segmentName.matches(it.name) }.orEmpty()
    private fun isLocked(file: File): Boolean {
        val name = file.name.lowercase(Locale.ROOT)
        return name.contains("_locked") || name.endsWith(".locked") || File(file.parentFile, file.name + ".lock").exists()
    }
    fun format(bytes: Long): String = String.format(Locale.US, "%.1f GB", bytes.toDouble() / GIB)
}
