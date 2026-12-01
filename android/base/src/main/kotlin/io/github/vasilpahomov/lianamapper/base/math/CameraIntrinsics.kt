package io.github.vasilpahomov.lianamapper.base.math

/**
 * A pinhole camera without distortion. Pixel coordinates: x to the right, y down, integer values at pixel
 * centres (so the centre of an image of width w is at (w - 1) / 2).
 */
data class CameraIntrinsics(
    val width: Int,
    val height: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
) {
    /** Camera-frame point -> pixel; null when the point is not in front of the camera. */
    fun project(pc: Vec3): Vec2? =
        if (pc.z <= 1e-9) null else Vec2(fx * pc.x / pc.z + cx, fy * pc.y / pc.z + cy)

    /** The unit direction, in the camera frame, of the ray through a pixel. */
    fun bearing(x: Double, y: Double): Vec3 = Vec3((x - cx) / fx, (y - cy) / fy, 1.0).normalized()

    /** True when the pixel position lies inside the image, at least [margin] pixels from its border. */
    fun contains(p: Vec2, margin: Double = 0.0): Boolean =
        p.x >= -0.5 + margin && p.y >= -0.5 + margin && p.x <= width - 0.5 - margin && p.y <= height - 0.5 - margin

    /** The same camera with the focal length multiplied by [k]. */
    fun scaledFocal(k: Double): CameraIntrinsics = copy(fx = fx * k, fy = fy * k)

    companion object {
        /** Square pixels, the principal point at the image centre. */
        fun centered(width: Int, height: Int, focalPx: Double) =
            CameraIntrinsics(width, height, focalPx, focalPx, (width - 1) / 2.0, (height - 1) / 2.0)
    }
}
