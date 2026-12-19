package dev.notecore.canvas.prototype

/** A true neighboring sample border, not repeated edge pixels. Null means explicit grid admission
 * failure: no silent shrink at the 128px/coordinate boundary. Render the expanded grid normally.
 */
internal fun BrushTileGridPoc.withGutter(pixels: Int): BrushTileGridPoc? {
    require(pixels in 0..4)
    if (width + 2 * pixels > 128 || height + 2 * pixels > 128) return null
    val expandedOrigin = PointD(origin.x - pixels * pixelSize, origin.y - pixels * pixelSize)
    if (kotlin.math.abs(expandedOrigin.x) > 1e9 || kotlin.math.abs(expandedOrigin.y) > 1e9) return null
    return copy(origin = expandedOrigin, width = width + 2 * pixels, height = height + 2 * pixels)
}

internal sealed interface BrushTilePixelBuild {
    data class Ready(val pixels: BrushTilePixelsPoc) : BrushTilePixelBuild
    data class Rejected(val reason: String) : BrushTilePixelBuild
    data object Cancelled : BrushTilePixelBuild
}

/** Owned immutable RGBA8 premultiplied byte payload. Source opacity is already resolved in the
 * mask and is applied exactly once. RGB input deliberately has no second alpha channel.
 * Pixel conversion is separately admitted; native copies/row padding require additional budget.
 */
internal class BrushTilePixelsPoc private constructor(
    val frame: FrameToken, val ownerLayer: LayerId, val grid: BrushPixelGridPoc,
    val rgb: Int, private val rgba: ByteArray,
) {
    val logicalBytes: Long get() = rgba.size.toLong()
    fun byteAt(offset: Int): Int = rgba[offset].toInt() and 255

    // The platform copy must neither modify these bytes nor retain the array or an address into it.
    internal fun readBytesForNativeCopy(copy: (ByteArray) -> Unit) = copy(rgba)

    companion object {
        /** Worker-local complete-region composition. No partial buffer can escape on failure. */
        internal class Composition(private val frame: FrameToken, private val layer: LayerId,
            private val grid: BrushPixelGridPoc, prefix: BrushTilePixelsPoc? = null,
            private val preserveThinPressure: Boolean = false,
        ) {
            // The caller must confirm that this exact canonical prefix is still valid.
            // Resume from the bytes to preserve per-contributor source-over rounding.
            private val rgba = if (prefix == null) ByteArray(grid.width * grid.height * 4) else {
                require(prefix.grid == grid && prefix.ownerLayer == layer &&
                    prefix.frame.sceneId == frame.sceneId && prefix.frame.sessionGeneration == frame.sessionGeneration)
                prefix.rgba.copyOf()
            }
            private var finished = false
            fun over(mask: BrushTileMaskPoc, rgb: Int, cancelled: () -> Boolean, destX: Int = 0, destY: Int = 0): Boolean {
                check(!finished)
                check(mask.frame == frame && mask.ownerLayer == layer)
                check(destX >= 0 && destY >= 0 && destX + mask.grid.width <= grid.width && destY + mask.grid.height <= grid.height)
                check(mask.grid.origin == PointD(grid.origin.x + destX * grid.pixelSize, grid.origin.y + destY * grid.pixelSize) &&
                    mask.grid.pixelSize == grid.pixelSize)
                check(mask.grid.samplesPerAxis == grid.samplesPerAxis ||
                    (preserveThinPressure && grid.samplesPerAxis == 1 && mask.grid.samplesPerAxis == 2))
                val covered = mask.coverageRectangle
                for (y in covered.top until covered.bottom) {
                    if (cancelled()) return false
                    for (x in covered.left until covered.right) {
                        val offset = ((y + destY) * grid.width + x + destX) * 4
                        if (offset % 1024 == 0 && cancelled()) return false
                        val alpha = mask.alphaByte(x, y)
                        if (alpha == 0) continue
                        if (alpha == 255) {
                            rgba[offset] = (rgb ushr 16).toByte()
                            rgba[offset + 1] = (rgb ushr 8).toByte()
                            rgba[offset + 2] = rgb.toByte()
                            rgba[offset + 3] = alpha.toByte()
                            continue
                        }
                        val inverse = 255 - alpha
                        for (channel in 0..3) {
                            val source = if (channel == 3) alpha else
                                (((rgb ushr (16 - channel * 8)) and 255) * alpha + 127) / 255
                            val dest = rgba[offset + channel].toInt() and 255
                            rgba[offset + channel] = (source + (dest * inverse + 127) / 255).coerceAtMost(255).toByte()
                        }
                    }
                }
                return !cancelled()
            }
            /** Composite a worker-owned, tightly packed premultiplied RGBA tile. */
            fun overRgba(source: ByteArray, width: Int, height: Int, destX: Int, destY: Int,
                cancelled: () -> Boolean,
            ): Boolean {
                check(!finished)
                check(width > 0 && height > 0 && source.size == width * height * 4)
                check(destX >= 0 && destY >= 0 && destX + width <= grid.width && destY + height <= grid.height)
                var offset = 0
                for (y in 0 until height) {
                    if (cancelled()) return false
                    for (x in 0 until width) {
                        val dest = ((y + destY) * grid.width + x + destX) * 4
                        val alpha = source[offset + 3].toInt() and 255
                        val inverse = 255 - alpha
                        for (channel in 0..3) {
                            val value = source[offset + channel].toInt() and 255
                            check(value <= alpha) { "Unpremultiplied object pixels" }
                            rgba[dest + channel] = (value + ((rgba[dest + channel].toInt() and 255) * inverse + 127) / 255).toByte()
                        }
                        offset += 4
                    }
                }
                return !cancelled()
            }

            fun finish(): BrushTilePixelsPoc {
                check(!finished); finished = true
                return BrushTilePixelsPoc(frame, layer, grid, 0, rgba)
            }
        }

        fun build(reader: BrushTileReaderPoc, rgb: Int, maxBytes: Long = 64 * 1024,
            cancelled: () -> Boolean = { false },
        ): BrushTilePixelBuild = convert(reader.frame, reader.ownerLayer, reader.grid, rgb, maxBytes, cancelled, reader::alphaByte)

        fun build(mask: BrushTileMaskPoc, rgb: Int, maxBytes: Long = 64 * 1024,
            cancelled: () -> Boolean = { false },
        ): BrushTilePixelBuild = convert(mask.frame, mask.ownerLayer, mask.grid, rgb, maxBytes, cancelled, mask::alphaByte)

        private fun convert(frame: FrameToken, layer: LayerId, grid: BrushTileGridPoc, rgb: Int,
            maxBytes: Long, cancelled: () -> Boolean, alphaAt: (Int, Int) -> Int,
        ): BrushTilePixelBuild {
            require(maxBytes > 0)
            if (rgb !in 0..0xffffff) return BrushTilePixelBuild.Rejected("rgb-range")
            if (cancelled()) return BrushTilePixelBuild.Cancelled
            val bytes = grid.width * grid.height * 4
            if (bytes > maxBytes) return BrushTilePixelBuild.Rejected("pixel-budget")
            val rgba = ByteArray(bytes)
            for (y in 0 until grid.height) for (x in 0 until grid.width) {
                val pixel = y * grid.width + x
                if (pixel % 256 == 0 && cancelled()) return BrushTilePixelBuild.Cancelled
                val alpha = alphaAt(x, y)
                val offset = pixel * 4
                rgba[offset] = (((rgb ushr 16 and 255) * alpha + 127) / 255).toByte()
                rgba[offset + 1] = (((rgb ushr 8 and 255) * alpha + 127) / 255).toByte()
                rgba[offset + 2] = (((rgb and 255) * alpha + 127) / 255).toByte()
                rgba[offset + 3] = alpha.toByte()
            }
            if (cancelled()) return BrushTilePixelBuild.Cancelled
            return BrushTilePixelBuild.Ready(BrushTilePixelsPoc(frame, layer, grid, rgb, rgba))
        }
    }
}
