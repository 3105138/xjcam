package com.xjcam.car

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.opengl.GLSurfaceView
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Live 2x2 preview of the single panoramic Camera2 stream. */
class CameraStripPreviewView(
    context: Context,
    private val cameraId: String,
    private val reportStatus: (String) -> Unit
) : GLSurfaceView(context), GLSurfaceView.Renderer {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("xjcam-preview-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val released = AtomicBoolean(false)

    private var oesTextureId = 0
    private var inputTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    @Volatile private var frameAvailable = false

    private var program = 0
    private var positionLocation = -1
    private var texCoordLocation = -1
    private var matrixLocation = -1
    private var samplerLocation = -1
    private var viewWidth = 1
    private var viewHeight = 1

    private val vertices = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texCoords = floatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        setBackgroundColor(android.graphics.Color.BLACK)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        createProgram()
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        oesTextureId = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val texture = SurfaceTexture(oesTextureId)
        inputTexture = texture
        texture.setOnFrameAvailableListener({
            frameAvailable = true
            requestRender()
        }, cameraHandler)
        openCamera(texture)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val texture = inputTexture ?: return
        if (frameAvailable) {
            try {
                texture.updateTexImage()
                frameAvailable = false
            } catch (e: Exception) {
                report("预览帧更新失败：" + e.message)
                return
            }
        }
        if (oesTextureId == 0 || program == 0) return

        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glEnableVertexAttribArray(texCoordLocation)
        vertices.position(0)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glUniform1i(samplerLocation, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        val transform = FloatArray(16)
        texture.getTransformMatrix(transform)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, transform, 0)

        val leftWidth = viewWidth / 2
        val bottomHeight = viewHeight / 2
        for (tile in 0 until 4) {
            val crop = CameraStripLayout.textureCoordinatesForTile(tile)
            texCoords.clear()
            texCoords.put(crop)
            texCoords.position(0)
            GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 0, texCoords)

            val x = if (tile % 2 == 0) 0 else leftWidth
            val y = if (tile < 2) bottomHeight else 0
            val w = if (tile % 2 == 0) leftWidth else viewWidth - leftWidth
            val h = if (tile < 2) viewHeight - bottomHeight else bottomHeight
            GLES20.glViewport(x, y, w, h)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(texCoordLocation)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(texture: SurfaceTexture) {
        try {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
                .orEmpty()
            val size = sizes.maxByOrNull { it.width.toLong() * it.height }
                ?: throw IllegalStateException("Camera ID " + cameraId + " 没有 SurfaceTexture 输出尺寸")
            texture.setDefaultBufferSize(size.width, size.height)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (released.get()) {
                        device.close()
                        return
                    }
                    camera = device
                    try {
                        val surface = Surface(texture)
                        cameraSurface = surface
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        request.addTarget(surface)
                        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        val fps = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        fps?.firstOrNull { it.lower == 15 && it.upper == 15 }?.let {
                            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                        }
                        device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (released.get()) {
                                    session.close()
                                    device.close()
                                    return
                                }
                                captureSession = session
                                try {
                                    session.setRepeatingRequest(request.build(), null, cameraHandler)
                                    report("Camera ID " + cameraId + "：四画面 2×2 预览中（" +
                                        size.width + "×" + size.height + " 输入）")
                                } catch (e: Exception) {
                                    report("Camera ID " + cameraId + " 启动四画面预览失败：" + e.message)
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                session.close()
                                report("Camera ID " + cameraId + " 预览会话配置失败")
                            }
                        }, cameraHandler)
                    } catch (e: Exception) {
                        device.close()
                        camera = null
                        report("Camera ID " + cameraId + " 创建预览会话失败：" + e.message)
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (camera === device) camera = null
                    report("Camera ID " + cameraId + " 已断开")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (camera === device) camera = null
                    report("Camera ID " + cameraId + " 打开失败，错误码 " + error)
                }
            }, cameraHandler)
        } catch (e: Exception) {
            report("Camera ID " + cameraId + " 打开失败：" + e.javaClass.simpleName + ": " + e.message)
        }
    }

    fun shutdown() {
        if (!released.compareAndSet(false, true)) return
        onPause()
        cameraHandler.post {
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.abortCaptures() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { camera?.close() }
            camera = null
            runCatching { cameraSurface?.release() }
            cameraSurface = null
            runCatching {
                inputTexture?.setOnFrameAvailableListener(null)
                inputTexture?.release()
            }
            inputTexture = null
            cameraThread.quitSafely()
        }
    }

    private fun report(message: String) {
        mainHandler.post { if (!released.get()) reportStatus(message) }
    }

    private fun createProgram() {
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
        if (linked[0] == 0) {
            val error = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            program = 0
            throw IllegalStateException("预览 GL 程序链接失败：" + error)
        }
        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        samplerLocation = GLES20.glGetUniformLocation(program, "sTexture")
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
            throw IllegalStateException("预览 GL Shader 编译失败：" + error)
        }
        return shader
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }
}