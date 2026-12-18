package io.github.vasilpahomov.lianamapper.recon

import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.AxisFit
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * From the adjusted model to the result: the canonical frame, positions for the LEDs that were not triangulated,
 * the status and the accuracy of every LED, the statistics and the guidance.
 */
internal class Finish(
    private val solver: Solver,
    private val camera: Camera,
    private val interpolateUnseen: Boolean,
    /** stations that decoded each LED, registered or not */
    private val seenBy: IntArray,
    private val sharedLeds: IntArray,
) {
    private val n = solver.ledCount
    private val stations = solver.stations

    // in the local frame: gravity-aligned, the axis (or the centroid) at x = y = 0
    private val pos = DoubleArray(3 * n) { Double.NaN }
    private val status = Array(n) { LedStatus.UNKNOWN }
    private val usedViews = IntArray(n)
    private val inlierViews = IntArray(n)
    private val sumSq = DoubleArray(n)
    private val sigmaWorld = DoubleArray(n) { Double.NaN }

    /** for a single-view LED: the station whose ray places it; -1 otherwise */
    private val rayStation = IntArray(n) { -1 }

    /** Null when no model worth the name is left. */
    fun build(): Reconstruction? {
        // a position that rests on fewer than two observations is not a triangulation
        for (j in 0 until n) if (solver.known(j) && solver.views(j) < 2) solver.setUnknown(j)
        var triangulated = 0
        for (j in 0 until n) if (solver.known(j)) triangulated++
        if (triangulated < MIN_MODEL_LEDS) return null

        val frame = Frames.of(solver)
        val axis = frame.axis
        var ox = 0.0
        var oy = 0.0
        if (axis != null) {
            ox = axis.ax
            oy = axis.ay
        } else {
            for (j in 0 until n) if (solver.known(j)) {
                ox += frame.points[3 * j]
                oy += frame.points[3 * j + 1]
            }
            ox /= triangulated
            oy /= triangulated
        }
        for (j in 0 until n) if (solver.known(j)) {
            pos[3 * j] = frame.points[3 * j] - ox
            pos[3 * j + 1] = frame.points[3 * j + 1] - oy
            pos[3 * j + 2] = frame.points[3 * j + 2]
        }

        val m = stations.size
        val stationInliers = IntArray(m)
        val stationSumSq = DoubleArray(m)
        val stationUsed = IntArray(m)
        val stationBad = IntArray(m)
        val residuals = measure(stationInliers, stationSumSq, stationUsed, stationBad)
        val k = solver.huberK
        var clipped = 0.0
        for (r in residuals) clipped += min(r, k) * min(r, k)
        val robustRms = if (residuals.isEmpty()) Double.NaN else sqrt(clipped / residuals.size)
        // the median of the norm of a 2-D Gaussian residual is 1.1774 sigma
        val s0 = max(MIN_SIGMA0_PX, 1.4826 * LinAlg.median(residuals.copyOf(), residuals.size) / 1.1774)
        for (j in 0 until n) {
            if (!solver.known(j)) continue
            status[j] = if (inlierViews[j] >= 3) LedStatus.MULTI_VIEW else LedStatus.TWO_VIEWS
            sigmaWorld[j] *= s0
        }
        val parallax = medianParallaxDeg()

        place(frame, ox, oy)

        // the canonical frame: z = 0 at mid height, the largest |coordinate| is 1, the first station at -90 degrees.
        // The height spans the placed LEDs, yet interpolated ones never decide it: wireEstimate gives such a LED a
        // z between those of the two triangulated LEDs around it. (They do count for the scale: x and y of the
        // far side of a tree may reach farther than anything measured, and the map file needs |coordinate| <= 1.)
        var zMin = Double.POSITIVE_INFINITY
        var zMax = Double.NEGATIVE_INFINITY
        for (j in 0 until n) {
            if (status[j] == LedStatus.UNKNOWN) continue
            zMin = min(zMin, pos[3 * j + 2])
            zMax = max(zMax, pos[3 * j + 2])
        }
        val zMid = (zMin + zMax) / 2.0
        val origin = Vec3(ox, oy, zMid)
        val qt = frame.q.transpose()
        val first = stations[solver.attached.min()]
        val firstCentre = frame.q * centre(first) - origin
        val gamma = if (hypot(firstCentre.x, firstCentre.y) > 0.0) -PI / 2.0 - atan2(firstCentre.y, firstCentre.x) else 0.0
        val cg = cos(gamma)
        val sg = sin(gamma)
        val turnBack = Mat3.rotZ(gamma).transpose()
        // the scale comes last: the largest |coordinate| depends on how the model is turned about Z
        var extent = 0.0
        for (j in 0 until n) {
            if (status[j] == LedStatus.UNKNOWN) continue
            val x = abs(cg * pos[3 * j] - sg * pos[3 * j + 1])
            val y = abs(sg * pos[3 * j] + cg * pos[3 * j + 1])
            extent = max(extent, max(x, max(y, abs(pos[3 * j + 2] - zMid))))
        }
        if (!(extent > 0.0) || !extent.isFinite()) return null
        val scale = 1.0 / extent

        val leds = ArrayList<LedPoint>(n)
        for (j in 0 until n) {
            val st = status[j]
            val p = if (st == LedStatus.UNKNOWN) {
                null
            } else {
                Vec3(
                    scale * (cg * pos[3 * j] - sg * pos[3 * j + 1]),
                    scale * (sg * pos[3 * j] + cg * pos[3 * j + 1]),
                    scale * (pos[3 * j + 2] - zMid),
                )
            }
            leds += LedPoint(
                index = j,
                position = p,
                status = st,
                seenBy = seenBy[j],
                usedViews = usedViews[j],
                reprojErrorPx = if (st.triangulated && usedViews[j] > 0) sqrt(sumSq[j] / usedViews[j]) else Double.NaN,
                sigma = if (st.triangulated) sigmaWorld[j] * scale else Double.NaN,
            )
        }

        val poses = ArrayList<StationPose>(m)
        val azimuth = DoubleArray(m) { Double.NaN }
        for (s in stations) {
            val a = s.inputIndex
            if (!s.registered) {
                poses += StationPose(s.id, registered = false, observations = s.size, sharedLeds = sharedLeds[a])
                continue
            }
            val r = Mat3.of(s.r)
            val pose = Pose(r * qt * turnBack, (r * (qt * origin) + Vec3(s.t[0], s.t[1], s.t[2])) * scale)
            val c = pose.center
            azimuth[a] = Frames.azimuthDeg(c.x, c.y)
            poses += StationPose(
                stationId = s.id,
                registered = true,
                pose = pose,
                azimuthDeg = azimuth[a],
                observations = s.size,
                sharedLeds = sharedLeds[a],
                inliers = stationInliers[a],
                rmsPx = if (stationInliers[a] > 0) sqrt(stationSumSq[a] / stationInliers[a]) else Double.NaN,
            )
        }

        val axisFit = axis?.let {
            // radius(z) of the fit, rewritten for the canonical z and the canonical unit of length
            val alpha = 1.0 / (scale * it.zScale)
            val delta = (zMid - it.z0) / it.zScale
            AxisFit(
                c0 = scale * (it.q0 + it.q1 * delta + it.q2 * delta * delta),
                c1 = scale * (it.q1 * alpha + 2.0 * it.q2 * alpha * delta),
                c2 = scale * it.q2 * alpha * alpha,
                relativeResidual = it.relativeResidual,
                winding = it.winding,
            )
        }

        // statistics
        var observationsTotal = 0
        var registeredObservations = 0
        var rejected = 0
        for (s in stations) {
            observationsTotal += s.size
            if (!s.registered) continue
            registeredObservations += s.size
            rejected += stationBad[s.inputIndex]
            // observations of a LED that was taken out of the model are rejected too, except the ray it is placed by
            for (i in 0 until s.size) {
                val j = s.led[i]
                if (!s.bad[i] && solver.lock[j] != Solver.FREE && rayStation[j] != s.inputIndex) rejected++
            }
        }
        val counts = IntArray(LedStatus.entries.size)
        for (j in 0 until n) counts[status[j].ordinal]++
        val height = scale * (zMax - zMin)
        val twoSigma = DoubleArray(n)
        var ns = 0
        for (j in 0 until n) if (status[j].triangulated && sigmaWorld[j].isFinite()) twoSigma[ns++] = 2.0 * sigmaWorld[j] * scale
        java.util.Arrays.sort(twoSigma, 0, ns)
        val relative = if (height > 0.0) 1.0 / height else Double.NaN

        val warnings = ArrayList<ReconWarning>()
        // the limit is in typical sigmas of the decoder when those are above a pixel: honest blur is not an error
        val medianSigma = Stations.medianSigma(stations)
        if (robustRms > MAX_ROBUST_RMS_PX * max(1.0, medianSigma)) warnings += ReconWarning.HIGH_RESIDUAL
        if (rejected > MAX_REJECTED_SHARE * registeredObservations) warnings += ReconWarning.MANY_REJECTED
        for (a in solver.attached) {
            val checked = stationUsed[a] + stationBad[a]
            if (stationInliers[a] < Solver.MIN_ATTACH_OBSERVATIONS || stationInliers[a] < Solver.MIN_INLIER_SHARE * checked) {
                warnings += ReconWarning.WEAK_STATION
                break
            }
        }
        val turned = solver.attached.any { stations[it].turned }
        val spreadLimit = if (turned) MAX_GRAVITY_SPREAD_TURNED_DEG else MAX_GRAVITY_SPREAD_DEG
        if (frame.spreadDeg > spreadLimit) warnings += ReconWarning.GRAVITY_INCONSISTENT

        val seen = seenBy.count { it > 0 }
        val stats = ReconStats(
            ledCount = n,
            seen = seen,
            multiView = counts[LedStatus.MULTI_VIEW.ordinal],
            twoViews = counts[LedStatus.TWO_VIEWS.ordinal],
            singleView = counts[LedStatus.SINGLE_VIEW.ordinal],
            interpolated = counts[LedStatus.INTERPOLATED.ordinal],
            unknown = counts[LedStatus.UNKNOWN.ordinal],
            stationsTotal = m,
            stationsRegistered = solver.attached.size,
            observationsTotal = observationsTotal,
            rejectedObservations = rejected,
            rmsReprojPx = robustRms,
            medianRelError = LinAlg.percentileSorted(twoSigma, ns, 50.0) * relative,
            p90RelError = LinAlg.percentileSorted(twoSigma, ns, 90.0) * relative,
            modelHeight = height,
            focalPx = camera.fx * solver.focal / solver.focalInitial,
            focalInitialPx = camera.fx,
            gravitySpreadDeg = frame.spreadDeg,
            warnings = warnings,
        )

        // which registered station contributed to the position of which LED, for the guidance
        val contributes = Array(m) { BooleanArray(0) }
        for (a in solver.attached) {
            val s = stations[a]
            val row = BooleanArray(n)
            for (i in 0 until s.size) {
                val j = s.led[i]
                row[j] = if (status[j].triangulated) solver.used(s, i) else rayStation[j] == a
            }
            contributes[a] = row
        }
        val guidance = GuidanceBuilder.withModel(
            ledCount = n,
            leds = leds,
            stationIds = IntArray(m) { stations[it].id },
            registered = BooleanArray(m) { stations[it].registered },
            azimuthDeg = azimuth,
            contributes = contributes,
            warnings = warnings,
            medianParallaxDeg = parallax,
            seen = seen,
            turned = BooleanArray(m) { stations[it].turned },
        )
        return Reconstruction(n, leds, poses, axisFit, stats, guidance)
    }

    private fun centre(s: Station): Vec3 {
        val c = DoubleArray(3)
        s.center(c, 0)
        return Vec3(c[0], c[1], c[2])
    }

    /**
     * Goes through the observations the model rests on: per LED the number of views, the reprojection error and
     * the normal matrix of its position (for sigma); per station the inliers. Returns the weighted residual
     * norms, pixels.
     */
    private fun measure(
        stationInliers: IntArray, stationSumSq: DoubleArray, stationUsed: IntArray, stationBad: IntArray,
    ): DoubleArray {
        val f = solver.focal
        val x = solver.x
        val normal = DoubleArray(9 * n)
        var total = 0
        for (a in solver.attached) total += stations[a].size
        val residuals = DoubleArray(total)
        var q = 0
        for (a in solver.attached) {
            val s = stations[a]
            val r = s.r
            for (i in 0 until s.size) {
                if (s.bad[i]) {
                    stationBad[a]++
                    continue
                }
                if (!solver.used(s, i)) continue
                val j = s.led[i]
                val px = r[0] * x[3 * j] + r[1] * x[3 * j + 1] + r[2] * x[3 * j + 2] + s.t[0]
                val py = r[3] * x[3 * j] + r[4] * x[3 * j + 1] + r[5] * x[3 * j + 2] + s.t[1]
                val pz = r[6] * x[3 * j] + r[7] * x[3 * j + 1] + r[8] * x[3 * j + 2] + s.t[2]
                val du = f * px / pz - s.u[i]
                val dv = f * py / pz - s.v[i]
                val w = s.weight[i]
                val weighted = sqrt(du * du + dv * dv) * w
                val raw = du * du + dv * dv * camera.aspect * camera.aspect
                usedViews[j]++
                sumSq[j] += raw
                stationUsed[a]++
                if (weighted <= solver.gate) {
                    inlierViews[j]++
                    stationInliers[a]++
                    stationSumSq[a] += raw
                }
                residuals[q++] = weighted
                val a00 = f / pz * w
                val a02 = -f * px / (pz * pz) * w
                val a12 = -f * py / (pz * pz) * w
                val xu0 = a00 * r[0] + a02 * r[6]
                val xu1 = a00 * r[1] + a02 * r[7]
                val xu2 = a00 * r[2] + a02 * r[8]
                val xv0 = a00 * r[3] + a12 * r[6]
                val xv1 = a00 * r[4] + a12 * r[7]
                val xv2 = a00 * r[5] + a12 * r[8]
                val o = 9 * j
                normal[o] += xu0 * xu0 + xv0 * xv0
                normal[o + 1] += xu0 * xu1 + xv0 * xv1
                normal[o + 2] += xu0 * xu2 + xv0 * xv2
                normal[o + 4] += xu1 * xu1 + xv1 * xv1
                normal[o + 5] += xu1 * xu2 + xv1 * xv2
                normal[o + 8] += xu2 * xu2 + xv2 * xv2
            }
        }
        // sigma of a LED, for a residual sigma of one pixel: the cameras are taken as exact, so the largest
        // eigenvalue of the inverse of its own normal block is its worst direction (depth, as a rule)
        val a = DoubleArray(9)
        val ev = DoubleArray(3)
        val evec = DoubleArray(9)
        for (j in 0 until n) {
            if (!solver.known(j)) continue
            val o = 9 * j
            a[0] = normal[o]; a[1] = normal[o + 1]; a[2] = normal[o + 2]
            a[3] = normal[o + 1]; a[4] = normal[o + 4]; a[5] = normal[o + 5]
            a[6] = normal[o + 2]; a[7] = normal[o + 5]; a[8] = normal[o + 8]
            LinAlg.symEigen(a, 3, ev, evec)
            sigmaWorld[j] = if (ev[0] > 0.0) sqrt(1.0 / ev[0]) else Double.NaN
        }
        return residuals.copyOf(q)
    }

    /** Median over the triangulated LEDs of the largest angle between two of the rays that see them, degrees. */
    private fun medianParallaxDeg(): Double {
        val centres = DoubleArray(3 * stations.size)
        for (a in solver.attached) stations[a].center(centres, 3 * a)
        val dirs = DoubleArray(3 * stations.size)
        val angles = DoubleArray(n)
        var count = 0
        for (j in 0 until n) {
            if (!solver.known(j)) continue
            var k = 0
            for (a in solver.attached) {
                val s = stations[a]
                val i = s.slot[j]
                if (i < 0 || !solver.used(s, i)) continue
                val dx = solver.x[3 * j] - centres[3 * a]
                val dy = solver.x[3 * j + 1] - centres[3 * a + 1]
                val dz = solver.x[3 * j + 2] - centres[3 * a + 2]
                val len = sqrt(dx * dx + dy * dy + dz * dz)
                dirs[3 * k] = dx / len
                dirs[3 * k + 1] = dy / len
                dirs[3 * k + 2] = dz / len
                k++
            }
            var smallest = 1.0
            for (p in 0 until k) for (q in p + 1 until k) {
                smallest = min(smallest, dirs[3 * p] * dirs[3 * q] + dirs[3 * p + 1] * dirs[3 * q + 1] + dirs[3 * p + 2] * dirs[3 * q + 2])
            }
            angles[count++] = Math.toDegrees(acos(smallest.coerceIn(-1.0, 1.0)))
        }
        return LinAlg.median(angles, count)
    }

    /**
     * Positions for the LEDs that are not triangulated, in the local frame.
     *
     * The wire estimate of a LED lies between its nearest triangulated neighbours: around the axis when the
     * garland winds around one (the number of turns is chosen so that the path is as long as the wire between
     * them, the short way round is wrong for half of every turn that was not seen), on a straight line
     * otherwise and then only across a few LEDs. A LED with a viewing ray is put on the ray, next to the estimate.
     *
     * LEDs before the first and after the last triangulated one are not extrapolated: one with a ray is placed
     * if a triangulated LED is within [ONE_SIDED_REACH] steps, the others stay UNKNOWN.
     */
    private fun place(frame: GravityFrame, ox: Double, oy: Double) {
        val axis = frame.axis
        val pitch = Wire.pitch(pos, n)
        val views = IntArray(n) { if (status[it].triangulated) usedViews[it] else 0 }
        val limit = Wire.longPitch(pos, views)
        val prev = IntArray(n)
        val next = IntArray(n)
        var last = -1
        for (j in 0 until n) {
            prev[j] = last
            if (status[j].triangulated) last = j
        }
        last = n
        for (j in n - 1 downTo 0) {
            next[j] = last
            if (status[j].triangulated) last = j
        }
        val q = frame.q.toArray()
        val estimate = DoubleArray(3)
        val c = DoubleArray(3)
        val d = DoubleArray(3)
        val point = DoubleArray(3)
        val best = DoubleArray(3)
        for (j in 0 until n) {
            if (status[j].triangulated) continue
            val a = prev[j]
            val b = next[j]
            val between = a >= 0 && b < n
            var haveEstimate = false
            if (between) {
                haveEstimate = wireEstimate(a, b, j, axis, pitch, estimate)
            } else if (a >= 0 && j - a <= ONE_SIDED_REACH) {
                System.arraycopy(pos, 3 * a, estimate, 0, 3)
                haveEstimate = true
            } else if (b < n && b - j <= ONE_SIDED_REACH) {
                System.arraycopy(pos, 3 * b, estimate, 0, 3)
                haveEstimate = true
            }
            if (!haveEstimate) continue

            var bestDistance = Double.POSITIVE_INFINITY
            if (solver.lock[j] != Solver.REJECTED) {
                for (k in solver.attached) {
                    val s = stations[k]
                    val i = s.slot[j]
                    // an ambiguous sighting on its own may be the reflection: it cannot place a LED
                    if (i < 0 || s.bad[i] || s.ambiguous[i]) continue
                    s.center(c, 0)
                    solver.worldRay(s, i, d, 0)
                    rotate(q, c)
                    rotate(q, d)
                    c[0] -= ox
                    c[1] -= oy
                    val along = max(0.0, (estimate[0] - c[0]) * d[0] + (estimate[1] - c[1]) * d[1] + (estimate[2] - c[2]) * d[2])
                    for (t in 0 until 3) point[t] = c[t] + along * d[t]
                    val distance = dist(point, 0, estimate, 0)
                    if (distance >= bestDistance) continue
                    // the wire holds for the placed point as well: a ray that takes the LED out of reach of its
                    // neighbours is a wrong sighting
                    if (limit > 0.0) {
                        if (a >= 0 && dist(point, 0, pos, 3 * a) > Wire.TWO_VIEW_FACTOR * limit * (j - a)) continue
                        if (b < n && dist(point, 0, pos, 3 * b) > Wire.TWO_VIEW_FACTOR * limit * (b - j)) continue
                    }
                    bestDistance = distance
                    System.arraycopy(point, 0, best, 0, 3)
                    rayStation[j] = k
                }
            }
            if (rayStation[j] >= 0) {
                System.arraycopy(best, 0, pos, 3 * j, 3)
                status[j] = LedStatus.SINGLE_VIEW
                usedViews[j] = 1
            } else if (between && interpolateUnseen) {
                System.arraycopy(estimate, 0, pos, 3 * j, 3)
                status[j] = LedStatus.INTERPOLATED
                usedViews[j] = 0
            }
        }
    }

    /** Where the wire puts LED [j] between the triangulated LEDs [a] < j < [b]; false when it cannot tell. */
    private fun wireEstimate(a: Int, b: Int, j: Int, axis: AxisModel?, pitch: Double, out: DoubleArray): Boolean {
        val gap = b - a
        val w = (j - a).toDouble() / gap
        val x0 = pos[3 * a]
        val y0 = pos[3 * a + 1]
        val z0 = pos[3 * a + 2]
        val x1 = pos[3 * b]
        val y1 = pos[3 * b + 1]
        val z1 = pos[3 * b + 2]
        if (axis == null || axis.winding == 0 || !(pitch > 0.0)) {
            if (gap > MAX_LINEAR_GAP) return false
            out[0] = x0 + w * (x1 - x0)
            out[1] = y0 + w * (y1 - y0)
            out[2] = z0 + w * (z1 - z0)
            return true
        }
        val a0 = atan2(y0, x0)
        val r0 = hypot(x0, y0)
        val r1 = hypot(x1, y1)
        val short = Frames.wrapRad(atan2(y1, x1) - a0)
        val arc = gap * pitch
        // the horizontal part of the wire between the two LEDs, to be matched by the arc around the axis
        val want = sqrt(max(arc * arc - (z1 - z0) * (z1 - z0), 0.0))
        var turn = short
        var least = Double.POSITIVE_INFINITY
        for (k in -3..3) {
            val cand = short + 2.0 * PI * k
            val penalty = abs(abs(cand) * (r0 + r1) / 2.0 - want) + if (cand * axis.winding < 0.0) 0.5 * want + 1e-9 else 0.0
            if (penalty < least) {
                least = penalty
                turn = cand
            }
        }
        // more than a turn between two known LEDs: where the wire runs in between is anybody's guess
        if (abs(turn) > 2.0 * PI) return false
        val angle = a0 + w * turn
        val r = r0 + w * (r1 - r0)
        out[0] = r * cos(angle)
        out[1] = r * sin(angle)
        out[2] = z0 + w * (z1 - z0)
        return true
    }

    private fun rotate(m: DoubleArray, v: DoubleArray) {
        val x = m[0] * v[0] + m[1] * v[1] + m[2] * v[2]
        val y = m[3] * v[0] + m[4] * v[1] + m[5] * v[2]
        val z = m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
        v[0] = x
        v[1] = y
        v[2] = z
    }

    private fun dist(a: DoubleArray, ao: Int, b: DoubleArray, bo: Int): Double {
        val dx = a[ao] - b[bo]
        val dy = a[ao + 1] - b[bo + 1]
        val dz = a[ao + 2] - b[bo + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    companion object {
        const val MIN_MODEL_LEDS = 4
        const val MIN_SIGMA0_PX = 0.5
        const val MAX_ROBUST_RMS_PX = 2.5
        const val MAX_REJECTED_SHARE = 0.08

        /**
         * Gravity spread (the largest angle between the "up" of two registered stations) above which the
         * stations disagree. The spread grows with the number of stations, and a tilt fixed in the phone
         * (accelerometer offset, camera mounted askew) turns with the phone round the garland: 2 degrees of it
         * give 4 degrees across a ring. Measured on the simulated pipeline (150 LEDs, the decoder, hand shake
         * 0.3 px, rings of 8 and 12 stations, 10 seeds each): 1 degree RMS per station gives 1.8..3.5 degrees
         * (3 would flag 4 rings in 20 of a good phone), 2 degrees RMS gives 3.6..7.0. Five passes 1 degree RMS
         * per station or 2 degrees fixed in the phone and still flags one station 6 degrees off the others.
         */
        const val MAX_GRAVITY_SPREAD_DEG = 5.0

        /**
         * [MAX_GRAVITY_SPREAD_DEG] when a registered station was shot with [CaptureMethod.TURN_OBJECT]. The phone
         * then stands still and reports one "up" in its own frame; what the spread measures is the axis the
         * object was turned about. A turntable tilted by beta from the vertical puts the "up" of the stations on
         * a cone of half-angle beta around its axis: two stations dTheta apart differ by about
         * 2 beta sin(dTheta / 2), twice the tilt across a ring, plus the offset of the accelerometer. The model
         * does not suffer from it: the bundle adjustment has no gravity term and absorbs the tilt, and +Z, the
         * mean of the cone, is within beta of the axis of the turntable (on it for a full ring), which is the
         * axis of the object standing on it. Ten passes a turntable tilted by up to about 5 degrees.
         */
        const val MAX_GRAVITY_SPREAD_TURNED_DEG = 10.0

        /** without an axis to go around, a straight line between two LEDs is trusted across this many steps */
        const val MAX_LINEAR_GAP = 5

        /** a LED outside the triangulated stretch of the wire is placed by its ray when a known LED is this near */
        const val ONE_SIDED_REACH = 3
    }
}
