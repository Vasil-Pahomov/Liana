package io.github.vasilpahomov.lianamapper.base.math

import kotlin.math.abs

/**
 * Position and orientation of a camera: the rigid transform world -> camera, Xc = r * Xw + t.
 *
 * The camera frame everywhere in this project is the one of the image as the sensor delivers it (not rotated
 * for display): x to the right of the image, y down, z forward along the optical axis.
 */
data class Pose(val r: Mat3, val t: Vec3) {
    /** World point -> camera frame. */
    fun apply(world: Vec3): Vec3 = r * world + t

    /** Camera-frame direction -> world direction. */
    fun rotateToWorld(dir: Vec3): Vec3 = r.transpose() * dir

    /** The optical centre in world coordinates. */
    val center: Vec3 get() = -(r.transpose() * t)

    /** The viewing direction (the optical axis) in world coordinates. */
    val forward: Vec3 get() = r.row(2)

    fun inverse(): Pose {
        val rt = r.transpose()
        return Pose(rt, -(rt * t))
    }

    /** This transform applied after [first]: compose(first).apply(X) == apply(first.apply(X)). */
    fun compose(first: Pose): Pose = Pose(r * first.r, r * first.t + t)

    companion object {
        val IDENTITY = Pose(Mat3.IDENTITY, Vec3.ZERO)

        /** A camera at [center] looking at [target], the top of its image as close to [up] as possible. */
        fun lookAt(center: Vec3, target: Vec3, up: Vec3 = Vec3.Z): Pose {
            val z = (target - center).normalized()
            var x = z cross up
            if (x.norm < 1e-9) x = z cross (if (abs(z.x) < 0.9) Vec3.X else Vec3.Y)
            x = x.normalized()
            val y = z cross x
            val r = Mat3.ofRows(x, y, z)
            return Pose(r, -(r * center))
        }
    }
}
