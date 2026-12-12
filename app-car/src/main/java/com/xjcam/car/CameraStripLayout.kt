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
        // Both mirror-camera images are upside down on the raw strip.
        // Rotate those two tiles by 180 degrees (horizontal + vertical flip).
        if (tile == 0 || tile == 1) {
            return floatArrayOf(right, 0f, left, 0f, right, 1f, left, 1f)
        }
        return floatArrayOf(left, 1f, right, 1f, left, 0f, right, 0f)
    }
}