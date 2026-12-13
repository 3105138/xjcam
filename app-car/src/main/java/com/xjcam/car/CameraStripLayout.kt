package com.xjcam.car

/**
 * Shared source-quarter mapping for both live preview and recording.
 * Source order: right mirror, rear, front, left mirror.
 * Destination order: top-left left-front, top-right right-front,
 * bottom-left front, bottom-right rear.
 */
object CameraStripLayout {
    private val sourceQuarterForTile = intArrayOf(3, 0, 2, 1)

    fun textureCoordinatesForTile(tile: Int): FloatArray {
        require(tile in 0..3)
        val quarter = sourceQuarterForTile[tile]
        val left = quarter / 4f
        val right = (quarter + 1) / 4f
        // The raw feed already has the correct left-right orientation for all four
        // views. Do not mirror any tile: sample each source quarter from left to right.
        // This shared mapping is used by both live preview and recording.
        return floatArrayOf(left, 0f, right, 0f, left, 1f, right, 1f)
    }
}