package com.xjcam.car

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** First milestone: discover which camera devices the vehicle HAL exposes to this package. */
class MainActivity : Activity() {
    private lateinit var reportView: TextView
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        inspectOrRequestPermission()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = "星舰 360 · 摄像头诊断"
            textSize = 22f
        }
        statusView = TextView(this).apply {
            text = "等待摄像头权限"
            textSize = 14f
            setPadding(0, 16, 0, 16)
        }
        val refresh = Button(this).apply {
            text = "重新扫描 Camera2"
            setOnClickListener { inspectOrRequestPermission() }
        }
        val copy = Button(this).apply {
            text = "复制诊断报告"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("XingJianCam camera report", reportView.text))
                statusView.text = "诊断报告已复制到剪贴板"
            }
        }
        reportView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val scroll = ScrollView(this).apply {
            addView(reportView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        root.addView(title)
        root.addView(statusView)
        root.addView(refresh)
        root.addView(copy)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun inspectOrRequestPermission() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        runCatching { CameraInventory.inspect(this) }
            .onSuccess { showReport(it) }
            .onFailure {
                statusView.text = "扫描失败：${it.javaClass.simpleName}: ${it.message}"
                reportView.text = android.util.Log.getStackTraceString(it)
            }
    }

    private fun showReport(report: JSONObject) {
        statusView.text = "扫描完成：发现 ${report.optInt("cameraCount")} 个 Camera2 设备"
        reportView.text = report.toString(2)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            inspectOrRequestPermission()
        } else if (requestCode == REQUEST_CAMERA) {
            statusView.text = "未授予摄像头权限，无法读取 Camera2 设备列表"
        }
    }

    companion object { private const val REQUEST_CAMERA = 1001 }
}
