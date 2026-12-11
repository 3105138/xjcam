package com.xjcam.car

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Range
import android.util.Size
import android.view.Surface
import com.pedro.encoder.input.sources.video.VideoSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * One Camera2 panoramic strip containing four physical camera views.
 *
 * Runtime inspection on the target head unit found Camera ID 1 producing a 5120x800
 * strip ordered left-to-right: right mirror, rear, front, left mirror. This source
 * opens that one camera and crops the four horizontal quarters into the requested layout:
 * top-left left-front (left mirror), top-right right-front (right mirror),
 * bottom-left front, bottom-right rear.
 */
class CameraStripVideoSource(
    private val context: android.content.Context,
    cameraIds: List<String>,
    private val status: (String) -> Unit = {}
) : VideoSource() {

    private data class Input(
        val id: String,
        var textureId: Int = 0,
        var texture: SurfaceTexture? = null,
        var surface: Surface? = null,
        var camera: CameraDevice? = null,
        var session: CameraCaptureSession? = null,
        var frameAvailable: Boolean = false
    )

    private val ids = cameraIds.distinct().take(1)
    private val running = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputSurface: Surface? = null
    private var program = 0
    private var positionLocation = -1
    private var texCoordLocation = -1
    private var matrixLocation = -1
    private var samplerLocation = -1
    private val inputs = mutableListOf<Input>()

    private val vertices: FloatBuffer = floatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val texCoords: FloatBuffer = floatBuffer(
        floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    )
    private val renderTask = object : Runnable {
        override fun run() {
            if (!running.get()) return
            try {
                renderFrame()
            } catch (e: Exception) {
                status("OpenGL 输出异常：${e.javaClass.simpleName}: ${e.message}")
            }
            handler?.postDelayed(this, (1000L / fps.coerceIn(1, 30)))
        }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        return ids.size == 1 && width >= 320 && height >= 180 && fps > 0
    }

    @SuppressLint("MissingPermission")
    override fun start(surfaceTexture: SurfaceTexture) {
        if (!running.compareAndSet(false, true)) return
        val worker = HandlerThread("xjcam-camera-gl", Process.THREAD_PRIORITY_DISPLAY)
        worker.start()
        thread = worker
        val workerHandler = Handler(worker.looper)
        handler = workerHandler
        workerHandler.post {
            try {
                initEgl(surfaceTexture)
                initProgram()
                createCameraInputs()
                ids.forEachIndexed { index, id -> openCamera(index, id) }
                status("正在打开四路合成视频源：Camera ID ${ids.first()}")
                workerHandler.post(renderTask)
            } catch (e: Exception) {
                status("初始化失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createCameraInputs() {
        val manager = context.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
        ids.forEach { id ->
            val textureNames = IntArray(1)
            GLES20.glGenTextures(1, textureNames, 0)
            val textureId = textureNames[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val characteristics = manager.getCameraCharacteristics(id)
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
                .orEmpty()
            if (sizes.isEmpty()) throw IllegalStateException("摄像头 $id 不支持 SurfaceTexture 输出")
            val chosen = sizes.maxByOrNull { it.width.toLong() * it.height }
                ?: throw IllegalStateException("摄像头 $id 没有可用的 SurfaceTexture 输出尺寸")
            val inputTexture = SurfaceTexture(textureId).apply {
                setDefaultBufferSize(chosen.width, chosen.height)
                setOnFrameAvailableListener({ input ->
                    val entry = inputs.firstOrNull { it.texture === input }
                    if (entry != null) entry.frameAvailable = true
                }, handler)
            }
            val entry = Input(id = id, textureId = textureId, texture = inputTexture)
            entry.surface = Surface(inputTexture)
            inputs += entry
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(index: Int, cameraId: String) {
        val manager = context.getSystemService(android.content.Context.CAMERA_SERVICE) as CameraManager
        val entry = inputs[index]
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!running.get()) {
                    camera.close()
                    return
                }
                entry.camera = camera
                try {
                    val builder = try {
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    } catch (_: Exception) {
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    }
                    builder.addTarget(entry.surface!!)
                    val characteristics = manager.getCameraCharacteristics(cameraId)
                    val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    chooseFpsRange(ranges?.toList().orEmpty())?.let {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                    builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    camera.createCaptureSession(listOf(entry.surface!!), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (!running.get()) {
                                session.close()
                                camera.close()
                                return
                            }
                            entry.session = session
                            try {
                                session.setRepeatingRequest(builder.build(), null, handler)
                                status("摄像头已连接：$cameraId")
                            } catch (e: Exception) {
                                status("摄像头 $cameraId 启动采集失败：${e.message}")
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            session.close()
                            status("摄像头 $cameraId 输出会话配置失败")
                        }
                    }, handler)
                } catch (e: Exception) {
                    camera.close()
                    entry.camera = null
                    status("摄像头 $cameraId 创建采集会话失败：${e.message}")
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (entry.camera === camera) entry.camera = null
                status("摄像头断开：$cameraId")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (entry.camera === camera) entry.camera = null
                status("摄像头 $cameraId 打开失败，错误码 $error")
            }
        }, handler)
    }

    private fun initEgl(target: SurfaceTexture) {
        target.setDefaultBufferSize(width, height)
        outputSurface = Surface(target)
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("eglGetDisplay 失败")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw IllegalStateException("eglInitialize 失败")
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw IllegalStateException("没有可用的 EGL config")
        }
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext 失败")
        val surfaceAttributes = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface, surfaceAttributes, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface 失败")
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw IllegalStateException("eglMakeCurrent 失败")
        }
    }

    private fun initProgram() {
        val vertexShader = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTextureMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTextureMatrix * aTexCoord).xy;
            }
        """.trimIndent()
        val fragmentShader = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexShader)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShader)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (linked[0] == 0) throw IllegalStateException("GL program link 失败：${GLES20.glGetProgramInfoLog(program)}")
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        samplerLocation = GLES20.glGetUniformLocation(program, "sTexture")
    }

    private fun renderFrame() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
        val input = inputs.firstOrNull() ?: return
        val texture = input.texture ?: return

        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        if (input.frameAvailable) {
            try {
                texture.updateTexImage()
                input.frameAvailable = false
            } catch (_: Exception) {
                return
            }
        }

        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glEnableVertexAttribArray(texCoordLocation)
        vertices.position(0)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glUniform1i(samplerLocation, 0)

        val textureMatrix = FloatArray(16)
        texture.getTransformMatrix(textureMatrix)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, textureMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)

        // Source strip, left-to-right: 0 right mirror, 1 rear, 2 front, 3 left mirror.
        // Destination layout: top-left left-front, top-right right-front,
        // bottom-left front, bottom-right rear.
        val tileWidth = width / 2
        val tileHeight = height / 2
        val sourceQuarterForTile = intArrayOf(3, 0, 2, 1)
        for (tile in 0 until 4) {
            setCropTexCoords(sourceQuarterForTile[tile])
            val x = if (tile % 2 == 0) 0 else tileWidth
            val y = if (tile < 2) tileHeight else 0
            val w = if (tile % 2 == 1) width - tileWidth else tileWidth
            val h = if (tile >= 2 && height % 2 != 0) height - tileHeight else tileHeight
            GLES20.glViewport(x, y, w, h)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(texCoordLocation)
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, System.nanoTime())
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun setCropTexCoords(tile: Int) {
        val left = tile / 4f
        val right = (tile + 1) / 4f
        texCoords.clear()
        texCoords.put(floatArrayOf(left, 1f, right, 1f, left, 0f, right, 0f))
        texCoords.position(0)
        GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 0, texCoords)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val error = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader 编译失败：$error")
        }
        return shader
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        val workerHandler = handler
        val worker = thread
        if (workerHandler != null && worker != null) {
            val latch = CountDownLatch(1)
            workerHandler.post {
                try {
                    cleanupOnGlThread()
                } finally {
                    latch.countDown()
                }
            }
            if (Thread.currentThread() !== worker) latch.await(4, TimeUnit.SECONDS)
            worker.quitSafely()
            if (Thread.currentThread() !== worker) worker.join(1500)
        }
        handler = null
        thread = null
    }

    private fun cleanupOnGlThread() {
        inputs.forEach { input ->
            runCatching { input.session?.stopRepeating() }
            runCatching { input.session?.abortCaptures() }
            runCatching { input.session?.close() }
            runCatching { input.camera?.close() }
            runCatching { input.surface?.release() }
            runCatching { input.texture?.release() }
            if (input.textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(input.textureId), 0)
        }
        inputs.clear()
        if (program != 0) GLES20.glDeleteProgram(program)
        program = 0
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        outputSurface?.release()
        outputSurface = null
    }

    override fun release() {
        stop()
    }

    override fun isRunning(): Boolean = running.get()

    private fun chooseSize(sizes: Array<out Size>, targetWidth: Int, targetHeight: Int): Size {
        val supported = sizes.toList()
        return supported.filter { it.width <= targetWidth && it.height <= targetHeight }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: supported.minBy { abs(it.width - targetWidth) + abs(it.height - targetHeight) }
    }

    private fun chooseFpsRange(ranges: List<Range<Int>>): Range<Int>? {
        if (ranges.isEmpty()) return null
        return ranges.firstOrNull { it.lower == 25 && it.upper == 25 }
            ?: ranges.firstOrNull { it.lower <= 25 && it.upper >= 25 }
            ?: ranges.minByOrNull { abs(it.upper - 25) }
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }
}
