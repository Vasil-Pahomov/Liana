package io.github.vasilpahomov.lianamapper.base.math

import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MathTest {
    private fun assertVec(expected: Vec3, actual: Vec3, eps: Double = 1e-9) {
        assertTrue(expected.distanceTo(actual) < eps, "expected $expected, got $actual")
    }

    @Test
    fun crossProductIsRightHanded() {
        assertVec(Vec3.Z, Vec3.X cross Vec3.Y)
        assertVec(Vec3.X, Vec3.Y cross Vec3.Z)
    }

    @Test
    fun elementaryRotations() {
        assertVec(Vec3.Y, Mat3.rotZ(PI / 2) * Vec3.X)
        assertVec(Vec3.Z, Mat3.rotX(PI / 2) * Vec3.Y)
        assertVec(Vec3.X, Mat3.rotY(PI / 2) * Vec3.Z)
    }

    @Test
    fun rodriguesMatchesElementaryRotationsAndInverts() {
        val w = Vec3(0.3, -0.7, 0.45)
        val r = Mat3.rodrigues(w)
        assertEquals(1.0, r.determinant(), 1e-12)
        assertVec(w, r.toRotationVector(), 1e-9)
        assertVec(Mat3.rotZ(0.8) * Vec3(1.0, 2.0, 3.0), Mat3.rodrigues(Vec3.Z * 0.8) * Vec3(1.0, 2.0, 3.0))
        // tiny and near-half-turn angles
        assertVec(Vec3(1e-10, 0.0, 0.0), Mat3.rodrigues(Vec3(1e-10, 0.0, 0.0)).toRotationVector(), 1e-15)
        val half = Vec3(0.0, 1.0, 0.0) * (PI - 1e-8)
        assertVec(half, Mat3.rodrigues(half).toRotationVector(), 1e-6)
    }

    @Test
    fun rotationBetweenTakesOneDirectionToAnother() {
        val a = Vec3(1.0, 2.0, -0.5)
        val b = Vec3(-0.2, 0.4, 3.0)
        assertVec(b.normalized(), Mat3.rotationBetween(a, b) * a.normalized())
        assertVec(-a.normalized(), Mat3.rotationBetween(a, -a) * a.normalized())
        assertEquals(Mat3.IDENTITY, Mat3.rotationBetween(a, a * 2.0))
    }

    @Test
    fun lookAtFollowsTheImageFrameConvention() {
        // looking along +Y of the world with Z up: the image x axis is world +X, the image y axis points down
        val pose = Pose.lookAt(Vec3(0.0, -3.0, 1.0), Vec3(0.0, 0.0, 1.0))
        assertVec(Vec3(0.0, -3.0, 1.0), pose.center)
        assertVec(Vec3.Y, pose.forward)
        assertVec(Vec3(0.0, 0.0, 3.0), pose.apply(Vec3(0.0, 0.0, 1.0)))
        val right = pose.apply(Vec3(1.0, 0.0, 1.0))
        assertTrue(right.x > 0.0)
        val above = pose.apply(Vec3(0.0, 0.0, 2.0))
        assertTrue(above.y < 0.0, "a point above the target must have a smaller image y")
        assertVec(Vec3(1.0, 2.0, 3.0), pose.inverse().apply(pose.apply(Vec3(1.0, 2.0, 3.0))))
        assertVec(Vec3.Z, pose.rotateToWorld(Vec3(0.0, -1.0, 0.0)))
    }

    @Test
    fun projectionAndBearingAreInverse() {
        val k = CameraIntrinsics.centered(1600, 1200, 1400.0)
        assertEquals(799.5, k.cx)
        val p = Vec3(0.4, -0.3, 2.5)
        val px = assertNotNull(k.project(p))
        assertVec(p.normalized(), k.bearing(px.x, px.y))
        assertNull(k.project(Vec3(0.0, 0.0, -1.0)))
        assertTrue(k.contains(px))
    }
}
