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
        // Tiles 0-2 (left mirror, right mirror, front) require horizontal mirroring.
        // The rear tile (3) remains horizontally unmirrored. All four keep the
        // vertical inversion needed to correct the raw panoramic feed orientation.
        return if (tile in 0..2) {
            floatArrayOf(right, 0f, left, 0f, right, 1f, left, 1f)
        } else {
            floatArrayOf(left, 0f, right, 0f, left, 1f, right, 1f)
        }
    }
}