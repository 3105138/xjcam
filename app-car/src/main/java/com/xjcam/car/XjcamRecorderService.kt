package com.xjcam.car

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Environment
import android.view.Surface
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.library.base.recording.RecordController
import com.pedro.library.rtmp.RtmpStream
import com.pedro.library.util.streamclient.RtmpStreamClient
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Owns the car-side recording and remote-publish lifecycle.
 * Start this service from the visible Activity after Camera permission has been granted.
 */
class XjcamRecorderService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var stream: RtmpStream? = null
    private var socket: WebSocket? = null
    private var enrollmentInProgress = false
    private var deviceId: String = ""
    private var pendingSessionId: String? = null
    private var activeSessionId: String? = null
    // Guard RootEncoder against overlapping startStream() calls, including
    // different signaling sessions arriving before its callbacks complete.
    private var remoteStartInProgress = false
    private var remoteStopInProgress = false
    private var ignoreNextRemoteDisconnect = false
    private var localRecordingPausedForRemote = false
    private var statusText = "准备中"
    private var segmentFile: File? = null
    private var pendingPreviewSurface: Surface? = null
    private var pendingPreviewWidth = 0
    private var pendingPreviewHeight = 0
    private var vehicleSignalReader: VehicleSignalReader? = null
    private var autoRecordingOwned = false
    private var autoStopLatched = false
    private var lastAutoStatus = ""
    private var recordingSessionActive = false
    private var rotatePending = false
    private var cameraStartInProgress = false
    private var pendingRemoteStartMessage: JSONObject? = null
    private var cameraRecoveryAttempts = 0

    private val vehiclePollTask = object : Runnable {
        override fun run() {
            pollAutomaticRecording()
            mainHandler.postDelayed(this, AUTO_RECORD_POLL_MS)
        }
    }

    private val rotateTask: Runnable = object : Runnable {
        override fun run() {
            if (!recordingSessionActive) return
            val current = stream
            if (current == null || !current.isRecording || localRecordingPausedForRemote ||
                activeSessionId != null || rotatePending
            ) {
                scheduleRotation()
                return
            }
            rotatePending = true
            runCatching { current.stopRecord() }.onFailure {
                rotatePending = false
                updateStatus("录像分片停止失败：${it.message}")
                scheduleRotation()
            }
        }
    }

    private val remoteBinder = object : ICarRecorder.Stub() {
        override fun startPreview(surface: Surface, width: Int, height: Int) {
            mainHandler.post {
                if (!surface.isValid || width <= 0 || height <= 0) {
                    updateStatus("预览 Surface 无效")
                    return@post
                }
                pendingPreviewSurface = surface
                pendingPreviewWidth = width
                pendingPreviewHeight = height
                val current = stream
                if (current == null) {
                    startPipeline(Intent().putExtra(EXTRA_CAMERA_IDS, "1"), startRecording = false)
                } else if (!current.isOnPreview) {
                    runCatching { current.startPreview(surface, width, height) }
                        .onFailure { updateStatus("启动共享预览失败：" + it.message) }
                }
            }
        }

        override fun stopPreview() {
            mainHandler.post {
                pendingPreviewSurface = null
                pendingPreviewWidth = 0
                pendingPreviewHeight = 0
                runCatching { if (stream?.isOnPreview == true) stream?.stopPreview() }
            }
        }

        override fun stopRecording() {
            mainHandler.post { stopRecordingInternal() }
        }

        override fun requestPairingQr() {
            mainHandler.post {
                connectControlSocketIfConfigured()
                sendSocket(JSONObject().put("type", "pairing_create"))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = remoteBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREVIEW_START -> startPipeline(intent, startRecording = false)
            ACTION_BOOT_START -> startControlSessionOnly(
                intent.getStringExtra(KeepAliveService.EXTRA_REASON) ?: "boot-start"
            )
            ACTION_WAKE_RECOVER -> {
                socket?.cancel()
                socket = null
                startControlSessionOnly(
                    intent.getStringExtra(KeepAliveService.EXTRA_REASON) ?: "vehicle-wake"
                )
                updateStatus("检测到车机唤醒，正在恢复服务器连接")
            }
            ACTION_START -> startPipeline(intent, startRecording = true)
            ACTION_STOP -> stopEverything()
            null -> startControlSessionOnly("sticky-service-restart")
            else -> if (stream == null) stopSelf()
        }
        // Recreate the background service if Android reclaims its process.
        return START_STICKY
    }

    private fun startControlSessionOnly(reason: String) {
        deviceId = getSharedPreferences(IDENTITY_PREFS, MODE_PRIVATE)
            .getString(KEY_DEVICE_ID, "").orEmpty().ifBlank { deviceId }
        connectControlSocketIfConfigured()
        android.util.Log.i("XJCamCore", "Control session started without camera; reason=" + reason)
        KeepAliveScheduler.recordDiagnostic(
            this,
            "Recorder 控制进程启动: " + reason + ", deviceIdSaved=" + deviceId.isNotBlank()
        )
        updateStatus("车机后台控制连接已启动，等待手机远程查看")
    }

    private fun startPipeline(intent: Intent, startRecording: Boolean) {
        cameraStartInProgress = true
        mainHandler.removeCallbacks(vehiclePollTask)
        mainHandler.post(vehiclePollTask)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty().ifBlank { deviceId }
        if (stream != null) {
            cameraStartInProgress = false
            connectControlSocketIfConfigured()
            if (startRecording) startRecordingInternal()
            val queuedRemoteStart = pendingRemoteStartMessage
            if (queuedRemoteStart != null) {
                pendingRemoteStartMessage = null
                mainHandler.post { handleStartPush(queuedRemoteStart) }
            }
            return
        }

        val ids = intent.getStringExtra(EXTRA_CAMERA_IDS).orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(1)
            .ifEmpty { listOf("1") }
        val videoSource = CameraStripVideoSource(this, ids) { message ->
            updateStatus(message)
        }
        val checker = object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                updateStatus("正在连接远程视频服务器")
            }

            override fun onConnectionSuccess() {
                remoteStartInProgress = false
                remoteStopInProgress = false
                // Remote viewing is rate-limited for the server's 3 Mbps uplink.
                runCatching { stream?.setVideoBitrateOnFly(REMOTE_VIDEO_BITRATE) }
                val session = pendingSessionId ?: return
                activeSessionId = session
                pendingSessionId = null
                sendSocket(JSONObject().put("type", "push_started").put("sessionId", session))
                updateStatus("远程推流已连接")
            }

            override fun onConnectionFailed(reason: String) {
                remoteStartInProgress = false
                remoteStopInProgress = false
                runCatching { stream?.setVideoBitrateOnFly(VIDEO_BITRATE) }
                val session = pendingSessionId ?: activeSessionId
                pendingSessionId = null
                activeSessionId = null
                resumeLocalRecording()
                if (session != null) {
                    sendSocket(JSONObject().put("type", "push_stopped")
                        .put("sessionId", session).put("reason", reason.take(160)))
                    sendBroadcast(Intent(ACTION_CAMERA_RELEASE).setPackage(packageName))
                }
                updateStatus("远程推流失败：" + reason)
            }

            override fun onDisconnect() {
                remoteStartInProgress = false
                remoteStopInProgress = false
                if (ignoreNextRemoteDisconnect) {
                    ignoreNextRemoteDisconnect = false
                    return
                }
                runCatching { stream?.setVideoBitrateOnFly(VIDEO_BITRATE) }
                val session = activeSessionId ?: pendingSessionId
                activeSessionId = null
                pendingSessionId = null
                resumeLocalRecording()
                if (session != null) {
                    sendSocket(JSONObject().put("type", "push_stopped")
                        .put("sessionId", session).put("reason", "rtmp_disconnected"))
                    sendBroadcast(Intent(ACTION_CAMERA_RELEASE).setPackage(packageName))
                }
                updateStatus("远程视频已断开")
            }

            override fun onAuthError() {
                updateStatus("RTMP 服务器认证失败")
            }

            override fun onAuthSuccess() {
                updateStatus("RTMP 服务器认证成功")
            }

            override fun onNewBitrate(bitrate: Long) {
                updateStatus("视频上行：" + (bitrate / 1000) + " kbps")
            }
        }

        try {
            // Camera foreground mode begins only when camera capture is actually required.
            startForegroundCompat()
            val newStream = RtmpStream(this, checker, videoSource, NoAudioSource())
            // Verify the RTMPS server certificate against the configured IP address.
            (newStream.getStreamClient() as? RtmpStreamClient)?.setTlsHostVerification(true)
            val videoReady = newStream.prepareVideo(
                VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_BITRATE, VIDEO_FPS, 1
            )
            val audioReady = newStream.prepareAudio(44_100, true, 64_000)
            if (!videoReady || !audioReady) {
                cameraStartInProgress = false
                rejectPendingRemoteStart("encoder_prepare_failed")
                updateStatus("硬件编码器初始化失败：video=" + videoReady + " audio=" + audioReady)
                newStream.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                return
            }
            stream = newStream
            cameraStartInProgress = false
            cameraRecoveryAttempts = 0
            connectControlSocketIfConfigured()
            startPendingPreviewIfReady()
            if (startRecording) {
                startRecordingInternal()
                updateStatus("四画面合成录像管线已启动")
            } else {
                updateStatus("四画面预览管线已就绪，等待显示窗口")
            }
            val queuedRemoteStart = pendingRemoteStartMessage
            if (queuedRemoteStart != null) {
                pendingRemoteStartMessage = null
                mainHandler.post { handleStartPush(queuedRemoteStart) }
            }
        } catch (e: Exception) {
            cameraStartInProgress = false
            stream?.release()
            stream = null
            stopForeground(STOP_FOREGROUND_REMOVE)

            // LingShi ships a CameraRecoveryActivity for this restricted case.
            // Use it only when Android explicitly rejects camera foreground
            // promotion; after the temporary visible page resumes, retry once.
            if (e is SecurityException &&
                cameraRecoveryAttempts == 0 &&
                CameraRecoveryActivity.request(this, 8)
            ) {
                cameraRecoveryAttempts++
                updateStatus("系统暂时限制后台摄像头启动，正在恢复前台权限后重试…")
                mainHandler.postDelayed({
                    startPipeline(intent, startRecording)
                }, 900L)
                return
            }

            rejectPendingRemoteStart("camera_start_failed")
            updateStatus("启动视频管线失败：" + e.javaClass.simpleName + ": " + e.message)
        }
    }

    private fun startPendingPreviewIfReady() {
        val surface = pendingPreviewSurface ?: return
        val width = pendingPreviewWidth
        val height = pendingPreviewHeight
        pendingPreviewSurface = null
        pendingPreviewWidth = 0
        pendingPreviewHeight = 0
        val current = stream ?: return
        if (!surface.isValid || width <= 0 || height <= 0) return
        runCatching {
            if (!current.isOnPreview) current.startPreview(surface, width, height)
            updateStatus("共享实时预览已启动")
        }.onFailure {
            updateStatus("启动共享实时预览失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun connectControlSocketIfConfigured() {
        if (socket != null || enrollmentInProgress) return
        val prefs = getSharedPreferences(IDENTITY_PREFS, MODE_PRIVATE)
        val savedDeviceId = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        val savedToken = prefs.getString(KEY_DEVICE_TOKEN, "").orEmpty()
        if (savedDeviceId.isNotBlank() && savedToken.isNotBlank()) {
            deviceId = savedDeviceId
            connectControlSocket(SERVER_WS_URL, savedToken)
            return
        }

        var installId = prefs.getString(KEY_INSTALL_ID, "").orEmpty()
        var installSecret = prefs.getString(KEY_INSTALL_SECRET, "").orEmpty()
        if (installId.isBlank() || installSecret.length != 64) {
            installId = java.util.UUID.randomUUID().toString()
            val random = java.security.SecureRandom()
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            installSecret = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            prefs.edit()
                .putString(KEY_INSTALL_ID, installId)
                .putString(KEY_INSTALL_SECRET, installSecret)
                .apply()
        }

        enrollmentInProgress = true
        updateStatus("正在自动注册车机并连接 XJCam 服务器…")
        val jsonType = "application/json; charset=utf-8".toMediaType()
        val payload = JSONObject()
            .put("installId", installId)
            .put("installSecret", installSecret)
            .toString()
            .toRequestBody(jsonType)
        val request = Request.Builder().url(SERVER_REGISTER_URL).post(payload).build()
        httpClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, error: java.io.IOException) {
                enrollmentInProgress = false
                updateStatus("自动注册服务器失败，15 秒后重试：" + error.message)
                scheduleServerReconnect()
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val responseText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    enrollmentInProgress = false
                    updateStatus("服务器自动注册失败：HTTP " + response.code)
                    scheduleServerReconnect()
                    return
                }
                val result = runCatching { JSONObject(responseText) }.getOrNull()
                val newDeviceId = result?.optString("deviceId").orEmpty()
                val newToken = result?.optString("deviceToken").orEmpty()
                if (newDeviceId.isBlank() || newToken.length < 24) {
                    enrollmentInProgress = false
                    updateStatus("服务器返回的车机注册信息无效")
                    scheduleServerReconnect()
                    return
                }
                prefs.edit()
                    .putString(KEY_DEVICE_ID, newDeviceId)
                    .putString(KEY_DEVICE_TOKEN, newToken)
                    .apply()
                mainHandler.post {
                    enrollmentInProgress = false
                    // Control-only startup intentionally has no camera stream.
                    // Registration must always continue to WebSocket authentication.
                    deviceId = newDeviceId
                    updateStatus("车机注册成功，正在建立服务器连接…")
                    connectControlSocket(SERVER_WS_URL, newToken)
                }
            }
        })
    }

    private fun scheduleServerReconnect() {
        mainHandler.postDelayed({
            if (socket == null && !enrollmentInProgress) {
                connectControlSocketIfConfigured()
            }
        }, SERVER_RECONNECT_DELAY_MS)
    }

    private fun configuredSegmentLengthMs(): Long {
        val minutes = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getInt(SettingsActivity.KEY_SEGMENT_MINUTES, 5)
            .let { if (it == 1 || it == 5 || it == 10) it else 5 }
        return minutes * 60_000L
    }

    private fun scheduleRotation() {
        mainHandler.removeCallbacks(rotateTask)
        if (recordingSessionActive) mainHandler.postDelayed(rotateTask, configuredSegmentLengthMs())
    }

    private fun startRecordingInternal(autoTriggered: Boolean = false) {
        val current = stream ?: return
        if (current.isRecording) {
            if (autoTriggered) autoRecordingOwned = true
            recordingSessionActive = true
            updateStatus("本地录像已经在运行")
            return
        }
        autoRecordingOwned = autoTriggered
        rotatePending = false
        if (!startNextSegment()) {
            autoRecordingOwned = false
            recordingSessionActive = false
            notifyRecordingState(false)
            return
        }
        recordingSessionActive = true
        scheduleRotation()
    }

    private fun stopRecordingInternal(autoStop: Boolean = false) {
        mainHandler.removeCallbacks(rotateTask)
        recordingSessionActive = false
        rotatePending = false
        val wasAuto = autoRecordingOwned
        autoRecordingOwned = false
        if (wasAuto && !autoStop) autoStopLatched = true
        stopCurrentRemote("recording_stopped")
        val current = stream
        if (current?.isRecording == true) {
            runCatching { current.stopRecord() }
                .onSuccess {
                    notifyRecordingState(false)
                    updateStatus(if (autoStop) "主驾车门已打开，自动录像已停止" else "录像已停止，实时预览保持开启")
                }
                .onFailure {
                    notifyRecordingState(false)
                    updateStatus("停止录像失败：" + it.message)
                }
        } else {
            notifyRecordingState(false)
            updateStatus("当前没有正在运行的本地录像")
        }
    }

    private fun startNextSegment(): Boolean {
        val current = stream ?: return false
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        val usb = prefs.getString(SettingsActivity.KEY_RECORD_STORAGE_MODE, SettingsActivity.STORAGE_INTERNAL) ==
            SettingsActivity.STORAGE_USB
        val snapshot = RecordingStorage.inspect(this, usb, create = true)
        val directory = snapshot.directory
        if (directory == null) {
            autoRecordingOwned = false
            updateStatus(snapshot.error ?: "录像目录不可用")
            notifyRecordingState(false)
            return false
        }

        val quotaGb = prefs.getInt(
            SettingsActivity.KEY_RECORD_QUOTA_GB,
            minOf(32, snapshot.maxQuotaGb)
        ).coerceIn(1, snapshot.maxQuotaGb)
        val duration = configuredSegmentLengthMs()
        val expectedBytes = (
            VIDEO_BITRATE.toLong() * duration / 8_000L * 1.20
        ).toLong()
        val room = RecordingStorage.makeRoom(
            directory,
            quotaGb.toLong() * RecordingStorage.GIB,
            expectedBytes,
            segmentFile
        )
        if (!room.success) {
            autoRecordingOwned = false
            updateStatus(room.reason ?: "录像空间不足，无法继续录像")
            notifyRecordingState(false)
            return false
        }
        if (room.deleted > 0) {
            updateStatus("达到录像空间上限，已循环删除最早的 ${room.deleted} 段录像")
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(directory, "${stamp}_panoramic.mp4")
        segmentFile = file
        return try {
            current.startRecord(file.absolutePath, RecordController.RecordTracks.VIDEO) { status ->
                when (status) {
                    RecordController.Status.STARTED,
                    RecordController.Status.RECORDING,
                    RecordController.Status.RESUMED -> {
                        notifyRecordingState(true)
                        updateStatus("正在录像：${file.name}")
                    }
                    RecordController.Status.PAUSED -> updateStatus("录像已暂停")
                    RecordController.Status.STOPPED -> {
                        if (segmentFile == file) segmentFile = null
                        notifyRecordingState(false)
                        saveFinishedSegment(file)
                        if (rotatePending && recordingSessionActive) {
                            rotatePending = false
                            if (startNextSegment()) {
                                scheduleRotation()
                            } else {
                                recordingSessionActive = false
                                autoRecordingOwned = false
                                mainHandler.removeCallbacks(rotateTask)
                            }
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            autoRecordingOwned = false
            notifyRecordingState(false)
            updateStatus("创建录像失败：${e.message}")
            false
        }
    }

    private fun saveFinishedSegment(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            updateStatus("录像文件不存在或为空：${file.absolutePath}")
            return
        }
        val quota = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getInt(SettingsActivity.KEY_RECORD_QUOTA_GB, 32).coerceAtLeast(1)
        val result = RecordingStorage.makeRoom(
            file.parentFile ?: return,
            quota.toLong() * RecordingStorage.GIB,
            0L,
            minimumFree = 0L
        )
        if (result.deleted > 0) {
            updateStatus("录像已保存，空间上限已触发并清理 ${result.deleted} 段最早录像")
        } else {
            updateStatus("录像已保存：${file.absolutePath}")
        }
    }

    private fun notifyRecordingState(active: Boolean) {
        sendBroadcast(
            Intent(ACTION_RECORDING_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_RECORDING_ACTIVE, active)
        )
    }

    private fun publishAutoStatus(message: String) {
        if (message == lastAutoStatus) return
        lastAutoStatus = message
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .edit().putString(SettingsActivity.KEY_AUTO_STATUS, message).apply()
        sendBroadcast(
            Intent(ACTION_AUTO_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_AUTO_STATUS, message)
        )
    }

    private fun pollAutomaticRecording() {
        val preferences = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        if (!preferences.getBoolean(SettingsActivity.KEY_AUTO_RECORD_ENABLED, false)) {
            if (autoRecordingOwned) {
                stopRecordingInternal()
                publishAutoStatus("自动录像已关闭，自动录像任务已停止")
            } else {
                publishAutoStatus("自动录像已关闭")
            }
            return
        }

        try {
            val reader = vehicleSignalReader ?: VehicleSignalReader(this).also {
                vehicleSignalReader = it
            }
            val state = reader.readState()
            val inPark = state.inPark
            val driverDoorOpen = state.driverDoorOpen

            if (inPark && !autoRecordingOwned) autoStopLatched = false

            val remoteInUse = activeSessionId != null || pendingSessionId != null
            if (!remoteInUse) {
                if (autoRecordingOwned && driverDoorOpen) {
                    autoStopLatched = true
                    stopRecordingInternal(autoStop = true)
                } else if (
                    !autoRecordingOwned &&
                    stream?.isRecording != true &&
                    !autoStopLatched &&
                    !inPark &&
                    !driverDoorOpen
                ) {
                    startRecordingInternal(autoTriggered = true)
                    publishAutoStatus("检测到车辆已离开 P 挡，正在自动启动录像")
                }
            }

            publishAutoStatus(
                "${state.source}：挡位=${state.gearRaw}（${if (inPark) "P挡" else "非P挡"}）；主驾车门=${state.doorRaw}（${if (driverDoorOpen) "打开" else "关闭"}）"
            )
        } catch (e: Exception) {
            val detail = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            publishAutoStatus("自动录像暂不可用：无法读取挡位/主驾车门信号（${detail}）")
        }
    }

    private fun connectControlSocket(url: String, token: String) {
        if (!(url.startsWith("wss://") || url.startsWith("ws://"))) {
            updateStatus("信令地址必须以 ws:// 或 wss:// 开头")
            return
        }
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            updateStatus("信令地址无效：${it.message}")
            return
        }
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                KeepAliveScheduler.recordDiagnostic(
                    this@XjcamRecorderService,
                    "WebSocket TCP/TLS 已建立，正在发送设备认证"
                )
                sendSocket(JSONObject()
                    .put("type", "hello")
                    .put("role", "device")
                    .put("deviceId", deviceId)
                    .put("token", token))
                updateStatus("已连接自建信令服务器，正在认证")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "welcome" -> {
                        KeepAliveScheduler.recordDiagnostic(
                            this@XjcamRecorderService,
                            "服务器已认证设备，设备在线"
                        )
                        updateStatus("设备已上线，等待手机远程查看")
                    }
                    "pairing_qr" -> sendBroadcast(
                        Intent(ACTION_PAIRING_QR).setPackage(packageName)
                            .putExtra(EXTRA_PAIRING_PAYLOAD, message.optString("payload"))
                    )
                    "phone_paired" -> updateStatus("手机已成功绑定")
                    "start_push" -> handleStartPush(message)
                    "stop_push" -> handleStopPush(message)
                    "error" -> updateStatus("服务器错误：${message.optString("code")}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) socket = null
                KeepAliveScheduler.recordDiagnostic(
                    this@XjcamRecorderService,
                    "WebSocket 连接失败: " + t.javaClass.simpleName + ": " + t.message +
                        ", http=" + (response?.code ?: -1)
                )
                updateStatus("信令连接失败：" + t.message + "，稍后自动重连")
                scheduleServerReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) socket = null
                KeepAliveScheduler.recordDiagnostic(
                    this@XjcamRecorderService,
                    "WebSocket 已关闭: code=" + code + ", reason=" + reason
                )
                updateStatus("信令连接已关闭：" + reason + "，稍后自动重连")
                scheduleServerReconnect()
            }
        })
    }

    private fun rejectPendingRemoteStart(reason: String) {
        val pending = pendingRemoteStartMessage
        pendingRemoteStartMessage = null
        val session = pending?.optString("sessionId").orEmpty()
        if (session.isNotBlank()) {
            sendSocket(
                JSONObject().put("type", "push_stopped")
                    .put("sessionId", session)
                    .put("reason", reason)
            )
        }
    }

    private fun handleStartPush(message: JSONObject) {
        val session = message.optString("sessionId")
        val url = message.optString("pushUrl")
        if (session.isBlank() || !(url.startsWith("rtmp://") || url.startsWith("rtmps://"))) {
            updateStatus("服务器下发的推流会话无效")
            return
        }
        val current = stream
        if (current == null) {
            if (pendingRemoteStartMessage?.optString("sessionId") == session) return
            pendingRemoteStartMessage = JSONObject(message.toString())
            if (!cameraStartInProgress) {
                updateStatus("手机已请求远程查看，正在按需打开摄像头")
                startPipeline(Intent().putExtra(EXTRA_CAMERA_IDS, "1"), startRecording = false)
            }
            return
        }
        // Ignore duplicate requests for the same session. If a different start
        // is already being negotiated, reject it explicitly instead of leaving
        // the phone waiting forever.
        if (activeSessionId == session || pendingSessionId == session) return
        if (remoteStartInProgress) {
            sendSocket(JSONObject().put("type", "push_stopped")
                .put("sessionId", session).put("reason", "another_stream_start_in_progress"))
            return
        }
        if (activeSessionId != null && activeSessionId != session) {
            sendSocket(JSONObject().put("type", "push_stopped")
                .put("sessionId", session).put("reason", "device_stream_already_active"))
            return
        }

        // A previous RTMP connection can outlive its signaling session. Stop
        // that stale publisher before starting the new session.
        val previousSession = activeSessionId ?: pendingSessionId
        val mustStopExistingStream = current.isStreaming || remoteStopInProgress
        if (previousSession != null) {
            activeSessionId = null
            pendingSessionId = null
            sendSocket(JSONObject().put("type", "push_stopped")
                .put("sessionId", previousSession).put("reason", "replaced"))
        }
        if (current.isStreaming && !remoteStopInProgress) {
            ignoreNextRemoteDisconnect = true
            remoteStopInProgress = true
            runCatching { current.stopStream() }
                .onFailure {
                    ignoreNextRemoteDisconnect = false
                    remoteStopInProgress = false
                    sendSocket(JSONObject().put("type", "push_stopped")
                        .put("sessionId", session).put("reason", "previous_stream_stop_failed"))
                    updateStatus("无法停止上一次 RTMP 推流：" + it.message)
                    return
                }
        }

        pendingSessionId = session
        remoteStartInProgress = true
        if (current.isRecording && !localRecordingPausedForRemote) {
            current.pauseRecord()
            localRecordingPausedForRemote = true
        }
        sendBroadcast(Intent(ACTION_CAMERA_TAKEOVER).setPackage(packageName))
        mainHandler.postDelayed({
            if (pendingSessionId != session) return@postDelayed
            // The old connection's disconnect callback is intentionally ignored.
            ignoreNextRemoteDisconnect = false
            // Re-check immediately before entering RootEncoder; callbacks and
            // signaling messages are serialized on the main thread.
            if (current.isStreaming) {
                remoteStartInProgress = false
                remoteStopInProgress = false
                pendingSessionId = null
                resumeLocalRecording()
                sendBroadcast(Intent(ACTION_CAMERA_RELEASE).setPackage(packageName))
                sendSocket(JSONObject().put("type", "push_stopped")
                    .put("sessionId", session).put("reason", "stale_stream_did_not_stop"))
                updateStatus("上一次远程推流未能停止，已取消本次启动；请重新点击远程查看")
                return@postDelayed
            }
            // Keep MediaMTX's RTMP user/pass query parameters intact.
            // RootEncoder parses these from the URL and includes them in the RTMP publish request.
            runCatching {
                current.startStream(url)
            }
                .onFailure {
                    remoteStartInProgress = false
                    pendingSessionId = null
                    resumeLocalRecording()
                    sendBroadcast(Intent(ACTION_CAMERA_RELEASE).setPackage(packageName))
                    sendSocket(JSONObject().put("type", "push_stopped")
                        .put("sessionId", session).put("reason", it.message ?: "start_failed"))
                    updateStatus("启动 RTMP 推流失败：" + it.message)
                }
        }, if (mustStopExistingStream) REMOTE_STREAM_RESTART_DELAY_MS else CAMERA_HANDOFF_DELAY_MS)
    }

    private fun handleStopPush(message: JSONObject) {
        val session = message.optString("sessionId")
        if (session.isNotBlank() && session != activeSessionId && session != pendingSessionId) return
        stopCurrentRemote(message.optString("reason", "server_requested"))
    }

    private fun stopCurrentRemote(reason: String) {
        val session = activeSessionId ?: pendingSessionId
        pendingSessionId = null
        activeSessionId = null
        val current = stream
        if (current?.isStreaming == true) {
            remoteStopInProgress = true
            remoteStartInProgress = false
            runCatching { current.setVideoBitrateOnFly(VIDEO_BITRATE) }
            runCatching { current.stopStream() }
        } else {
            remoteStopInProgress = false
            remoteStartInProgress = false
        }
        resumeLocalRecording()
        if (session != null) {
            sendSocket(JSONObject().put("type", "push_stopped")
                .put("sessionId", session).put("reason", reason.take(160)))
            sendBroadcast(Intent(ACTION_CAMERA_RELEASE).setPackage(packageName))
        }
        updateStatus("远程查看已结束")
    }

    private fun resumeLocalRecording() {
        if (localRecordingPausedForRemote) {
            localRecordingPausedForRemote = false
            runCatching { stream?.resumeRecord() }
        }
    }

    private fun sendSocket(message: JSONObject) {
        socket?.send(message.toString())
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "XingJianCam 录像", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun updateStatus(message: String) {
        statusText = message
        ensureNotificationChannel()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification())
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, message))
    }

    private fun startForegroundCompat() {
        ensureNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("XingJianCam")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
    }

    private fun stopEverything() {
        cameraStartInProgress = false
        pendingRemoteStartMessage = null
        mainHandler.removeCallbacks(rotateTask)
        mainHandler.removeCallbacks(vehiclePollTask)
        runCatching { vehicleSignalReader?.close() }
        vehicleSignalReader = null
        stopCurrentRemote("service_stopped")
        runCatching { stream?.stopRecord() }
        runCatching { stream?.release() }
        stream = null
        pendingPreviewSurface = null
        socket?.close(1000, "service_stopped")
        socket = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(rotateTask)
        mainHandler.removeCallbacks(vehiclePollTask)
        runCatching { vehicleSignalReader?.close() }
        vehicleSignalReader = null
        runCatching { stream?.release() }
        stream = null
        pendingPreviewSurface = null
        socket?.close(1000, "service_destroyed")
        socket = null
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_PREVIEW_START = "com.xjcam.car.PREVIEW_START"
        const val ACTION_BOOT_START = "com.xjcam.car.BOOT_START"
        const val ACTION_WAKE_RECOVER = "com.xjcam.car.WAKE_RECOVER"
        const val ACTION_START = "com.xjcam.car.START"
        const val ACTION_STOP = "com.xjcam.car.STOP"
        const val ACTION_STATUS = "com.xjcam.car.STATUS"
        const val ACTION_RECORDING_STATE = "com.xjcam.car.RECORDING_STATE"
        const val ACTION_AUTO_STATUS = "com.xjcam.car.AUTO_STATUS"
        const val ACTION_CAMERA_TAKEOVER = "com.xjcam.car.CAMERA_TAKEOVER"
        const val ACTION_CAMERA_RELEASE = "com.xjcam.car.CAMERA_RELEASE"
        const val ACTION_PAIRING_QR = "com.xjcam.car.PAIRING_QR"
        const val EXTRA_PAIRING_PAYLOAD = "pairing_payload"
        const val EXTRA_STATUS = "status"
        const val EXTRA_RECORDING_ACTIVE = "recording_active"
        const val EXTRA_AUTO_STATUS = "auto_status"
        const val EXTRA_CAMERA_IDS = "camera_ids"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_WS_URL = "ws_url"
        const val EXTRA_DEVICE_TOKEN = "device_token"
        private const val IDENTITY_PREFS = "xjcam_device_identity"
        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_INSTALL_SECRET = "install_secret"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val SERVER_REGISTER_URL = "https://193.112.171.83/api/device/register"
        private const val SERVER_WS_URL = "wss://193.112.171.83/ws"
        private const val SERVER_RECONNECT_DELAY_MS = 15_000L
        private const val CHANNEL_ID = "xjcam_recording"
        private const val NOTIFICATION_ID = 3801
        private const val VIDEO_WIDTH = 1280
        private const val VIDEO_HEIGHT = 720
        private const val VIDEO_BITRATE = 2_500_000
        private const val REMOTE_VIDEO_BITRATE = 1_200_000
        private const val VIDEO_FPS = 25
        private const val CAMERA_HANDOFF_DELAY_MS = 700L
        private const val REMOTE_STREAM_RESTART_DELAY_MS = 1_500L
        private const val AUTO_RECORD_POLL_MS = 250L
    }
}
