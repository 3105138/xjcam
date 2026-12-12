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
        // Camera ID 1's first source quarter (right mirror) is horizontally reversed.
        // Flip only the top-right destination tile; recording shares this same mapping.
        val flipHorizontal = tile == 1
        val u0 = if (flipHorizontal) right else left
        val u1 = if (flipHorizontal) left else right
        return floatArrayOf(u0, 1f, u1, 1f, u0, 0f, u1, 0f)
    }
}