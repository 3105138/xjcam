package com.xjcam.car

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File
import java.util.Locale

/** USB volume discovery mirrors LingShi's StorageManager + UUID mapping. */
internal object RecordingStorage {
    const val GIB = 1024L * 1024L * 1024L
    private val segmentName = Regex("\\d{8}_\\d{6}_panoramic\\.mp4")

    data class Snapshot(
        val label: String,
        val root: File?,
        val directory: File?,
        val uuid: String?,
        val total: Long,
        val free: Long,
        val used: Long,
        val error: String? = null,
        val notice: String? = null
    ) {
        val maxQuotaGb: Int get() = (total / GIB).coerceIn(1L, 2000L).toInt()
    }

    data class QuotaResult(val success: Boolean, val deleted: Int, val reason: String? = null)

    private data class VolumeMapping(
        val volume: StorageVolume,
        val root: File,
        val appPath: File?
    )

    fun inspect(context: Context, usb: Boolean, create: Boolean): Snapshot =
        if (usb) inspectUsb(context, create) else inspectInternal(context, create)

    private fun inspectInternal(context: Context, create: Boolean): Snapshot {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(context.filesDir, "Movies")
        val directory = File(base, "XJCam")
        val error = ensureDirectory(directory, create, false, null)
        return Snapshot(
            "内部存储", base, if (error == null) directory else null, null,
            base.totalSpace, base.usableSpace,
            if (directory.isDirectory) recordingBytes(directory) else 0L, error
        )
    }

    private fun inspectUsb(context: Context, create: Boolean): Snapshot {
        val storageManager = context.getSystemService(StorageManager::class.java)
            ?: return Snapshot("U盘", null, null, null, 0L, 0L, 0L, "车机没有提供 StorageManager")

        val volumes = runCatching { storageManager.storageVolumes }.getOrElse {
            return Snapshot("U盘", null, null, null, 0L, 0L, 0L,
                "读取 StorageManager 卷列表失败：${it.message}")
        }

        // Match app-specific paths to their owning StorageVolume by UUID.
        val appPaths = runCatching { context.getExternalFilesDirs(null).filterNotNull() }
            .getOrElse {
                return Snapshot("U盘", null, null, null, 0L, 0L, 0L,
                    "读取外部存储目录列表失败：${it.message}")
            }

        val mountedNonPrimary = volumes.filter { volume ->
            runCatching {
                volume.state.equals(Environment.MEDIA_MOUNTED, ignoreCase = true) &&
                    !volume.isPrimary
            }.getOrDefault(false)
        }

        if (mountedNonPrimary.isEmpty()) {
            val states = volumes.joinToString { volume ->
                "uuid=${volume.uuid ?: "null"}, state=${volume.state}, primary=${runCatching { volume.isPrimary }.getOrDefault(false)}"
            }
            return Snapshot("U盘", null, null, null, 0L, 0L, 0L,
                "没有检测到已挂载的非主存储卷。StorageVolume：${states}")
        }

        val mappings = mutableListOf<VolumeMapping>()
        for (appPath in appPaths) {
            val owningVolume = runCatching { storageManager.getStorageVolume(appPath) }.getOrNull() ?: continue
            val mounted = mountedNonPrimary.firstOrNull { candidate ->
                when {
                    candidate.uuid != null && owningVolume.uuid != null ->
                        candidate.uuid == owningVolume.uuid
                    else -> candidate == owningVolume
                }
            } ?: continue
            val root = volumeRoot(mounted, appPath) ?: continue
            if (mappings.none {
                    it.volume.uuid == mounted.uuid && it.root.absolutePath == root.absolutePath
                }) {
                mappings += VolumeMapping(mounted, root, appPath)
            }
        }

        // Vendor builds sometimes expose StorageVolume.getDirectory() but no
        // app-specific-path mapping. Try the mounted volume's own root.
        if (mappings.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (volume in mountedNonPrimary) {
                val root = runCatching { volume.directory }.getOrNull() ?: continue
                if (root.exists() && root.isDirectory) {
                    mappings += VolumeMapping(volume, root, null)
                }
            }
        }

        if (mappings.isEmpty()) {
            val details = mountedNonPrimary.joinToString {
                "uuid=${it.uuid ?: "null"}, state=${it.state}, desc=${runCatching { it.getDescription(context) }.getOrDefault("?")}"
            }
            return Snapshot("U盘", null, null, null, 0L, 0L, 0L,
                "检测到外部卷，但不能映射到根目录。${details}")
        }

        val prefs = context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val savedUuid = prefs.getString(SettingsActivity.KEY_USB_UUID, null)
        val selected = mappings.firstOrNull { it.volume.uuid == savedUuid } ?: mappings.first()
        selected.volume.uuid?.let {
            prefs.edit().putString(SettingsActivity.KEY_USB_UUID, it).apply()
        }

        val volume = selected.volume
        val root = selected.root
        val label = runCatching { volume.getDescription(context) }.getOrDefault("U盘")

        // MANAGE_EXTERNAL_STORAGE does not override this head unit's read-only
        // mount policy for the removable-volume root. Use /XJCam only when it
        // is genuinely writable; otherwise use this USB volume's app-specific
        // external-files directory, which Android grants to this package.
        val rootDirectory = File(root, "XJCam")
        var directory = rootDirectory
        var error: String? = null
        var notice: String? = null

        val rootError = when {
            rootDirectory.isDirectory && rootDirectory.canWrite() -> null
            root.canWrite() -> ensureDirectory(rootDirectory, create, true, volume.uuid)
            else -> "U盘根目录对当前应用只读：" + root.absolutePath
        }

        if (rootError != null) {
            val appBase = selected.appPath
            if (appBase != null) {
                val appDirectory = File(appBase, "XJCam")
                val appError = ensureDirectory(appDirectory, create, true, volume.uuid)
                if (appError == null) {
                    directory = appDirectory
                    notice = "U盘根目录不可写，已自动改用此U盘的应用专属目录；录像仍保存在U盘。"
                } else {
                    error = rootError + "；应用专属目录备用路径也失败：" + appError
                }
            } else {
                error = rootError + "；系统未返回此U盘的应用专属可写目录。"
            }
        }

        if (error == null && !directory.isDirectory) {
            error = ensureDirectory(directory, create, true, volume.uuid)
        }

        return Snapshot(
            label, root, if (error == null) directory else null,
            volume.uuid, root.totalSpace, root.usableSpace,
            if (directory.isDirectory) recordingBytes(directory) else 0L,
            error, notice
        )
    }

    private fun volumeRoot(volume: StorageVolume, appPath: File): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { volume.directory }.getOrNull()?.let { root ->
                if (root.exists() && root.isDirectory) return root
            }
        }
        return rootFromAppSpecificPath(appPath)
    }

    private fun rootFromAppSpecificPath(appPath: File): File? {
        val path = appPath.absolutePath
        val dataMarker = path.indexOf("/Android/data/")
        if (dataMarker > 0) return File(path.substring(0, dataMarker))
        val obbMarker = path.indexOf("/Android/obb/")
        if (obbMarker > 0) return File(path.substring(0, obbMarker))
        return null
    }

    private fun ensureDirectory(directory: File, create: Boolean, usb: Boolean, uuid: String?): String? {
        val root = directory.parentFile
        val accessGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            Environment.isExternalStorageManager()

        if (root == null || !root.exists() || !root.isDirectory) {
            return "存储根目录无效：${root?.absolutePath ?: "null"}；UUID=${uuid ?: "内部"}"
        }
        if (directory.exists()) {
            if (!directory.isDirectory) return "目标路径已存在但不是文件夹：${directory.absolutePath}"
            if (!directory.canWrite()) {
                return "XJCam文件夹已存在但当前应用不可写：目标=${directory.absolutePath}；" +
                    "根目录可写=${root.canWrite()}；所有文件访问=${accessGranted}；UUID=${uuid ?: "内部"}"
            }
            return null
        }
        if (!create) return "XJCam文件夹尚不存在：${directory.absolutePath}"

        val created = runCatching { directory.mkdirs() }.getOrElse {
            return "创建XJCam目录发生异常：${it.javaClass.simpleName}: ${it.message}；" +
                "目标=${directory.absolutePath}；根目录可写=${root.canWrite()}；" +
                "所有文件访问=${accessGranted}；UUID=${uuid ?: "内部"}"
        }
        if (!created && !(directory.exists() && directory.isDirectory)) {
            return "无法创建XJCam文件夹；目标=${directory.absolutePath}；" +
                "根目录存在=${root.exists()}；根目录可写=${root.canWrite()}；" +
                "所有文件访问=${accessGranted}；USB=${usb}；UUID=${uuid ?: "内部"}；" +
                "请检查车机是否实际授予此U盘卷写权限"
        }
        if (!directory.isDirectory || !directory.canWrite()) {
            return "XJCam目录已创建但不可写：${directory.absolutePath}；UUID=${uuid ?: "内部"}"
        }
        return null
    }

    fun makeRoom(
        directory: File,
        quotaBytes: Long,
        neededBytes: Long,
        protected: File? = null,
        minimumFree: Long = 96L * 1024L * 1024L
    ): QuotaResult {
        val files = recordingFiles(directory)
        var used = files.sumOf { it.length() }
        var deleted = 0
        val protectedPath = protected?.absolutePath
        val candidates = files.filter { it.absolutePath != protectedPath && !isLocked(it) }
            .sortedBy { it.name }.toMutableList()

        fun enough(): Boolean =
            used + neededBytes <= quotaBytes &&
                directory.usableSpace >= neededBytes + minimumFree

        while (!enough() && candidates.isNotEmpty()) {
            val oldest = candidates.removeAt(0)
            val size = oldest.length()
            if (oldest.delete()) {
                used = (used - size).coerceAtLeast(0L)
                deleted++
            }
        }
        return QuotaResult(
            enough(), deleted,
            if (enough()) null else "录像上限或U盘剩余空间不足，没有可删除的旧录像"
        )
    }

    fun recordingBytes(directory: File): Long =
        recordingFiles(directory).sumOf { it.length() }

    private fun recordingFiles(directory: File): List<File> =
        directory.listFiles()?.filter { it.isFile && segmentName.matches(it.name) }.orEmpty()

    private fun isLocked(file: File): Boolean {
        val name = file.name.lowercase(Locale.ROOT)
        return name.contains("_locked") || name.endsWith(".locked") ||
            File(file.parentFile, file.name + ".lock").exists()
    }

    fun format(bytes: Long): String =
        String.format(Locale.US, "%.1f GB", bytes.toDouble() / GIB)
}
