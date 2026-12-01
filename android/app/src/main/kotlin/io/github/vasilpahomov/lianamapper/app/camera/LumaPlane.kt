package io.github.vasilpahomov.lianamapper.app.camera

import java.nio.Buffer
import java.nio.ByteBuffer

/**
 * Copies the luma plane of a camera image into [dst] as [width] x [height] bytes without padding, which is what
 * LumaFrame holds.
 *
 * The rows of a plane are [rowStride] bytes apart, and the stride is often larger than the width (rows padded
 * to 16 or 64 bytes). The last row may end with its last pixel: the buffer then holds
 * `(height - 1) * rowStride + width` bytes, so copying `rowStride * height` bytes would run over its end.
 *
 * The plane starts at the position of [src]; the position of [src] itself is not moved.
 *
 * @param pixelStride bytes between the pixels of a row: always 1 for the Y plane of YUV_420_888
 */
fun copyLumaPlane(src: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int, dst: ByteArray) {
    require(width > 0 && height > 0) { "empty plane ${width}x$height" }
    require(pixelStride >= 1 && rowStride >= (width - 1) * pixelStride + 1) { "row stride $rowStride, pixel stride $pixelStride, width $width" }
    require(dst.size >= width * height) { "the buffer has ${dst.size} bytes, ${width}x$height needs ${width * height}" }
    val plane = src.duplicate()
    val base = plane.position()
    val needed = (height - 1).toLong() * rowStride + (width - 1).toLong() * pixelStride + 1
    require(plane.remaining() >= needed) { "the plane has ${plane.remaining()} bytes, $needed are needed" }

    if (pixelStride == 1 && rowStride == width) {
        plane.get(dst, 0, width * height)
        return
    }
    if (pixelStride == 1) {
        // Positioned through the type Buffer: the override in ByteBuffer that returns a ByteBuffer is newer than
        // the oldest Android this runs on, and a call compiled against it would not link there.
        val cursor: Buffer = plane
        for (y in 0 until height) {
            cursor.position(base + y * rowStride)
            plane.get(dst, y * width, width)
        }
        return
    }
    var out = 0
    for (y in 0 until height) {
        var at = base + y * rowStride
        for (x in 0 until width) {
            dst[out++] = plane.get(at)
            at += pixelStride
        }
    }
}
