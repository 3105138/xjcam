package com.xjcam.car

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Build
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only Camera2 inventory. This deliberately does not open cameras or
 * assume that Android exposes the vehicle's four physical cameras to third-party apps.
 */
object CameraInventory {
    @SuppressLint("MissingPermission")
    fun inspect(context: Context): JSONObject {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val result = JSONObject()
        val cameras = JSONArray()
        result.put("package", context.packageName)
        result.put("cameraCount", manager.cameraIdList.size)
        val concurrentSets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.concurrentCameraIds
        } else emptySet()
        result.put("concurrentCameraIdSets", JSONArray().apply {
            concurrentSets.forEach { ids -> put(JSONArray().apply { ids.forEach { put(it) } }) }
        })

        for (cameraId in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val physicalIds = if (Build.VERSION.SDK_INT >= 28) chars.physicalCameraIds else emptySet()
            val item = JSONObject()
                .put("cameraId", cameraId)
                .put("hardwareLevel", chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)?.let(::hardwareLevelName) ?: "unknown")
                .put("lensFacing", chars.get(CameraCharacteristics.LENS_FACING)?.let(::lensFacingName) ?: "unknown")
                .put("sensorOrientation", chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: JSONObject.NULL)
                .put("flashAvailable", chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: JSONObject.NULL)
                .put("surfaceTextureSizes", sizesToJson(sizes))
                .put("aeTargetFpsRanges", fpsRangesToJson(fpsRanges?.toList().orEmpty()))
                .put("capabilities", intArrayToJson(capabilities))
                .put("physicalCameraIds", JSONArray().apply { physicalIds.forEach { put(it) } })
            cameras.put(item)
        }
        result.put("cameras", cameras)
        return result
    }

    private fun sizesToJson(sizes: Array<out Size>) = JSONArray().apply {
        sizes.sortedByDescending { it.width.toLong() * it.height }.forEach {
            put(JSONObject().put("width", it.width).put("height", it.height))
        }
    }

    private fun fpsRangesToJson(ranges: List<android.util.Range<Int>>) = JSONArray().apply {
        ranges.forEach { put("${it.lower}-${it.upper}") }
    }

    private fun intArrayToJson(values: IntArray?) = JSONArray().apply {
        values?.forEach { put(it) }
    }

    private fun hardwareLevelName(value: Int): String = when (value) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"
        else -> "unknown($value)"
    }

    private fun lensFacingName(value: Int): String = when (value) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "back"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
        else -> "unknown($value)"
    }
}
