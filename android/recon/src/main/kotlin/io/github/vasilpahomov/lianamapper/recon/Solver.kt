package io.github.vasilpahomov.lianamapper.recon

import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The incremental reconstruction: a two-view start, stations attached one by one, bundle adjustment after every
 * step, outlier rejection at the end.
 *
 * World frame: the levelled frame of the first station of the start pair (z up as measured there), the baseline
 * of the start pair is the unit of length. The canonical frame is made afterwards, see [Finish].
 */
internal class Solver(
    val stations: List<Station>,
    val ledCount: Int,
    val focalInitial: Double,
    private val refineFocal: Boolean,
) {
    var focal = focalInitial
        private set

    /** LED positions, 3 per LED; NaN where the LED is not triangulated */
    val x = DoubleArray(3 * ledCount) { Double.NaN }

    /** LEDs taken out of the triangulation by the wire rule or the radial filter, see the constants */
    val lock = ByteArray(ledCount)

    /** registered stations in the order they joined; the first is the fixed camera of the adjustment */
    val attached = ArrayList<Int>()

    /** a pair with enough shared LEDs existed: when the start fails all the same, parallax is what was missing */
    var sawOverlap = false
        private set

    /** the residual above which an observation is an outlier, and the Huber threshold, of the last adjustment */
    var gate = MIN_GATE
        private set
    var huberK = BundleAdjustment.MIN_HUBER_K
        private set

    // ambiguous observations (a second spot decoded to the same LED) take no part until the model stands
    private var useAmbiguous = false

    private val triangulator = Triangulator()

    /** per station and observation: found grossly off by the last [grossLeds] */
    private val gross = Array(stations.size) { BooleanArray(stations[it].size) }
    private val rayCs = DoubleArray(3 * stations.size)
    private val rayDs = DoubleArray(3 * stations.size)

    // scratch of the vote among the rays of a LED, see settle()
    private val voteStation = IntArray(stations.size)
    private val voteSlot = IntArray(stations.size)
    private val voteCs = DoubleArray(3 * stations.size)
    private val voteDs = DoubleArray(3 * stations.size)
    private val pairCs = DoubleArray(6)
    private val pairDs = DoubleArray(6)
    private val votePoint = DoubleArray(3)
    private val voteBest = DoubleArray(3)
    private val voteIn = BooleanArray(stations.size)
    private var voteSum = 0.0

    // the observations of the last adjustment, in its order
    private var lastCount = 0
    private var lastStation = IntArray(0)
    private var lastSlot = IntArray(0)
    private var lastResidual = DoubleArray(0)
    private var lastScore = Double.POSITIVE_INFINITY

    fun known(led: Int): Boolean = !x[3 * led].isNaN()

    /** Whether the observation may shape the geometry: not rejected, not ambiguous. */
    private fun solid(s: Station, i: Int): Boolean = !s.bad[i] && !s.ambiguous[i]

    /** Whether the observation enters the adjustment and the statistics, given that its LED has a position. */
    fun used(s: Station, i: Int): Boolean {
        if (s.bad[i] || (s.ambiguous[i] && !useAmbiguous)) return false
        val o = 3 * s.led[i]
        if (x[o].isNaN()) return false
        return s.r[6] * x[o] + s.r[7] * x[o + 1] + s.r[8] * x[o + 2] + s.t[2] > MIN_DEPTH
    }

    /** The unit ray of an observation in the levelled frame of its station. */
    private fun levelledRay(s: Station, i: Int, out: DoubleArray, o: Int) {
        val u = s.u[i]
        val v = s.v[i]
        val k = 1.0 / sqrt(u * u + v * v + focal * focal)
        val a = s.level
        out[o] = (a[0] * u + a[1] * v + a[2] * focal) * k
        out[o + 1] = (a[3] * u + a[4] * v + a[5] * focal) * k
        out[o + 2] = (a[6] * u + a[7] * v + a[8] * focal) * k
    }

    /** The unit ray of an observation of a registered station in the world frame. */
    fun worldRay(s: Station, i: Int, out: DoubleArray, o: Int) {
        val u = s.u[i]
        val v = s.v[i]
        val k = 1.0 / sqrt(u * u + v * v + focal * focal)
        val r = s.r
        out[o] = (r[0] * u + r[3] * v + r[6] * focal) * k
        out[o + 1] = (r[1] * u + r[4] * v + r[7] * focal) * k
        out[o + 2] = (r[2] * u + r[5] * v + r[8] * focal) * k
    }

    /** From the yaw and the translation in the levelled frame to the pose: R = A^T Rz(phi), t = A^T tau. */
    private fun setPose(s: Station, phi: Double, tau: DoubleArray) {
        val a = s.level
        val c = cos(phi)
        val sn = sin(phi)
        for (i in 0 until 3) {
            s.r[3 * i] = a[i] * c + a[3 + i] * sn
            s.r[3 * i + 1] = -a[i] * sn + a[3 + i] * c
            s.r[3 * i + 2] = a[6 + i]
            s.t[i] = a[i] * tau[0] + a[3 + i] * tau[1] + a[6 + i] * tau[2]
        }
    }

    private fun sharedSolid(a: Station, b: Station): Int {
        var count = 0
        for (i in 0 until a.size) {
            if (!solid(a, i)) continue
            val k = b.slot[a.led[i]]
            if (k >= 0 && solid(b, k)) count++
        }
        return count
    }

    /** Rows of the yaw search for station [s]: one per LED it shares with each registered station. */
    private fun rows(s: Station): YawSearch? {
        var n = 0
        for (k in attached) n += sharedSolid(s, stations[k])
        if (n == 0) return null
        val xs = DoubleArray(3 * n)
        val ds = DoubleArray(3 * n)
        val cs = DoubleArray(3 * n)
        val centre = DoubleArray(3)
        var row = 0
        for (k in attached) {
            val other = stations[k]
            other.center(centre, 0)
            for (i in 0 until s.size) {
                if (!solid(s, i)) continue
                val j = other.slot[s.led[i]]
                if (j < 0 || !solid(other, j)) continue
                levelledRay(s, i, xs, 3 * row)
                worldRay(other, j, ds, 3 * row)
                cs[3 * row] = centre[0]
                cs[3 * row + 1] = centre[1]
                cs[3 * row + 2] = centre[2]
                row++
            }
        }
        return YawSearch(n, xs, ds, cs, homogeneous = attached.size == 1 && centre[0] == 0.0 && centre[1] == 0.0 && centre[2] == 0.0)
    }

    /**
     * Triangulates the LEDs from the solid observations of the registered stations. [onlyNew] leaves the LEDs
     * that have a position alone; otherwise every position is recomputed and a LED whose rays no longer
     * intersect loses it.
     */
    fun retriangulate(onlyNew: Boolean) {
        for (j in 0 until ledCount) {
            if (lock[j] != FREE) {
                setUnknown(j)
                continue
            }
            if (onlyNew && known(j)) continue
            triangulate(j)
        }
    }

    /**
     * Triangulates one LED from the solid observations of the registered stations, without those marked [gross]
     * when [avoidGross]. False, and the LED unknown, when the rays do not allow it.
     */
    private fun triangulate(led: Int, avoidGross: Boolean = false): Boolean {
        var k = 0
        for (a in attached) {
            val s = stations[a]
            val i = s.slot[led]
            if (i < 0 || !solid(s, i) || (avoidGross && gross[a][i])) continue
            s.center(rayCs, 3 * k)
            worldRay(s, i, rayDs, 3 * k)
            k++
        }
        if (triangulator.triangulate(rayCs, rayDs, k, x, 3 * led)) return true
        setUnknown(led)
        return false
    }

    fun setUnknown(led: Int) {
        x[3 * led] = Double.NaN
        x[3 * led + 1] = Double.NaN
        x[3 * led + 2] = Double.NaN
    }

    private fun knownCount(): Int = (0 until ledCount).count { known(it) }

    /**
     * Bundle adjustment of everything registered. With [reject] every LED that has a residual above the gate is
     * looked into, see [settle]: at most one of its observations is dropped per call (dropping all at once loses
     * a LED with three views and one outlier, because the outlier drags the point and every residual grows).
     * Returns the number of LEDs something was changed for.
     *
     * With [trim] (the start and the attachment of a station) the LEDs that [grossLeds] finds are left out of the
     * adjustment and triangulated again at the adjusted poses afterwards; the residuals and the score of the
     * adjustment are then those of every used observation, so that a pose cannot look good by leaving LEDs out.
     */
    fun adjust(reject: Boolean, trim: Boolean = false): Int {
        val m = attached.size
        val left = if (trim && m >= 2) grossLeds() else null
        var n = 0
        for (a in attached) {
            val s = stations[a]
            for (i in 0 until s.size) if (used(s, i) && (left == null || !left[s.led[i]])) n++
        }
        lastCount = n
        lastScore = Double.POSITIVE_INFINITY
        if (n == 0 || m < 2) return 0
        val pointOf = IntArray(ledCount) { -1 }
        val ledOf = IntArray(min(n, ledCount))
        var points = 0
        val obsCamera = IntArray(n)
        val obsPoint = IntArray(n)
        val obsU = DoubleArray(n)
        val obsV = DoubleArray(n)
        val obsW = DoubleArray(n)
        lastStation = IntArray(n)
        lastSlot = IntArray(n)
        var q = 0
        for ((cam, a) in attached.withIndex()) {
            val s = stations[a]
            for (i in 0 until s.size) {
                if (!used(s, i)) continue
                val j = s.led[i]
                if (left != null && left[j]) continue
                if (pointOf[j] < 0) {
                    pointOf[j] = points
                    ledOf[points++] = j
                }
                obsCamera[q] = cam
                obsPoint[q] = pointOf[j]
                obsU[q] = s.u[i]
                obsV[q] = s.v[i]
                obsW[q] = s.weight[i]
                lastStation[q] = a
                lastSlot[q] = i
                q++
            }
        }
        val rs = DoubleArray(9 * m)
        val ts = DoubleArray(3 * m)
        for ((cam, a) in attached.withIndex()) {
            System.arraycopy(stations[a].r, 0, rs, 9 * cam, 9)
            System.arraycopy(stations[a].t, 0, ts, 3 * cam, 3)
        }
        val xs = DoubleArray(3 * points)
        for (p in 0 until points) System.arraycopy(x, 3 * ledOf[p], xs, 3 * p, 3)

        val ba = BundleAdjustment(
            m, rs, ts, points, xs, focal, n, obsCamera, obsPoint, obsU, obsV, obsW,
            refineFocal = refineFocal && m >= MIN_STATIONS_FOR_FOCAL, focalPrior = focalInitial,
        )
        ba.run()
        for ((cam, a) in attached.withIndex()) {
            System.arraycopy(rs, 9 * cam, stations[a].r, 0, 9)
            System.arraycopy(ts, 3 * cam, stations[a].t, 0, 3)
        }
        for (p in 0 until points) System.arraycopy(xs, 3 * p, x, 3 * ledOf[p], 3)
        focal = ba.focal
        huberK = ba.huberK
        gate = max(MIN_GATE, 3.0 * ba.huberK)
        lastResidual = ba.residual
        lastScore = ba.cost / n
        if (left != null) {
            // at the adjusted poses, from the rays that are not off; failing that (two views, one of them off),
            // from all of them, so that the residuals below show the disagreement
            for (j in 0 until ledCount) if (left[j] && !triangulate(j, avoidGross = true)) triangulate(j)
            measureAll()
        }

        var changed = 0
        if (reject) {
            val suspect = BooleanArray(points)
            for (i in 0 until n) if (ba.residual[i] > gate) suspect[obsPoint[i]] = true
            for (p in 0 until points) if (suspect[p] && settle(ledOf[p])) changed++
        }
        return changed
    }

    /**
     * The LEDs one of whose observations is grossly off at the current poses, those observations marked in
     * [gross]; null when there are none.
     *
     * A wrong observation of a LED that two or three stations see pulls the cameras along the weakest direction
     * of the geometry. The Huber loss bounds how hard a residual pulls, not how far a weak geometry gives way: on
     * the prototype's scene with outliers anywhere in the image, an adjustment of 15 LEDs from two stations went
     * from a pose 2 degrees off to one 25 degrees off. Such LEDs sit out the adjustments while stations are being
     * attached; the outlier rounds at the end decide which of their observations is wrong.
     *
     * "Grossly off" is judged against the typical residual of the same station: a station that has just joined
     * is off everywhere by the error of its first pose, the others are not.
     */
    private fun grossLeds(): BooleanArray? {
        var out: BooleanArray? = null
        var largest = 0
        for (a in attached) largest = max(largest, stations[a].size)
        val r = DoubleArray(largest)
        val sorted = DoubleArray(largest)
        for (a in attached) {
            val s = stations[a]
            val flags = gross[a]
            var k = 0
            for (i in 0 until s.size) {
                flags[i] = false
                r[i] = Double.NaN
                if (!used(s, i)) continue
                r[i] = residualAt(s, i, x, 3 * s.led[i])
                sorted[k++] = r[i]
            }
            if (k == 0) continue
            val limit = max(MIN_GATE, 3.0 * max(BundleAdjustment.MIN_HUBER_K, 2.0 * 1.4826 * LinAlg.median(sorted, k)))
            for (i in 0 until s.size) {
                if (!(r[i] > limit)) continue
                flags[i] = true
                if (out == null) out = BooleanArray(ledCount)
                out[s.led[i]] = true
            }
        }
        return out
    }

    /**
     * The residuals of every used observation at the current state into the "last" arrays, and the robust cost
     * per observation with the Huber threshold of the last adjustment: after an adjustment that left LEDs out,
     * so that neither a station nor a pose can look good by what was left out.
     */
    private fun measureAll() {
        var n = 0
        for (a in attached) {
            val s = stations[a]
            for (i in 0 until s.size) if (used(s, i)) n++
        }
        lastCount = n
        lastStation = IntArray(n)
        lastSlot = IntArray(n)
        lastResidual = DoubleArray(n)
        var q = 0
        var sum = 0.0
        val k = huberK
        for (a in attached) {
            val s = stations[a]
            for (i in 0 until s.size) {
                if (!used(s, i)) continue
                val r = residualAt(s, i, x, 3 * s.led[i])
                lastStation[q] = a
                lastSlot[q] = i
                lastResidual[q] = r
                sum += if (r < k) r * r else 2.0 * k * r - k * k
                q++
            }
        }
        lastScore = if (n > 0) sum / n else Double.POSITIVE_INFINITY
    }

    /**
     * Decides what is wrong with a LED one of whose observations does not fit; true when something was changed.
     *
     * The residuals at the adjusted position cannot tell: that position is a compromise between the right rays
     * and the wrong one, and the largest residual is then a right ray's about one time in four. So the rays
     * vote: every pair of rays that meet is a candidate position, the one most of the other rays pass wins, and
     * the observation farthest from it is dropped. Only that one: the next pass looks again.
     *
     * When no two rays meet (a LED with two views, as a rule), or two different positions have equal support
     * (a wrong observation that lies on the epipolar line of a right one), nothing here says which is right. The
     * LED is then taken out of the triangulation with all its rays kept, and the wire chooses one ([ONE_RAY]).
     */
    private fun settle(led: Int): Boolean {
        var k = 0
        for (a in attached) {
            val s = stations[a]
            val i = s.slot[led]
            if (i < 0 || !used(s, i)) continue
            s.center(rayCs, 3 * k)
            worldRay(s, i, rayDs, 3 * k)
            voteStation[k] = a
            voteSlot[k] = i
            k++
        }
        if (k < 2) return false
        var bestCount = 0
        var bestSum = Double.POSITIVE_INFINITY
        var meets = false
        for (a in 0 until k) for (b in a + 1 until k) {
            val count = support(a, b, k)
            if (count < 0) continue
            meets = true
            if (count > bestCount || (count == bestCount && count > 0 && voteSum < bestSum)) {
                bestCount = count
                bestSum = voteSum
                System.arraycopy(votePoint, 0, voteBest, 0, 3)
            }
        }
        if (bestCount < 2) {
            // rays too parallel to be intersected in pairs cannot vote: the largest residual has to do
            if (k > 2 && !meets) return dropWorstOfLastAdjustment(led)
            return dispute(led)
        }
        var inliers = 0
        for (c in 0 until k) {
            voteIn[c] = residualAt(stations[voteStation[c]], voteSlot[c], voteBest) <= gate
            if (voteIn[c]) {
                System.arraycopy(rayCs, 3 * c, voteCs, 3 * inliers, 3)
                System.arraycopy(rayDs, 3 * c, voteDs, 3 * inliers, 3)
                inliers++
            }
        }
        if (inliers < k) {
            // a pair that is not part of the winning position and has as many rays behind it
            for (a in 0 until k) for (b in a + 1 until k) {
                if (voteIn[a] && voteIn[b]) continue
                if (support(a, b, k) >= bestCount) return dispute(led)
            }
        }
        // the position from all the rays that agree, not only from the two that found it
        if (inliers > 2 && triangulator.triangulate(voteCs, voteDs, inliers, votePoint, 0)) System.arraycopy(votePoint, 0, voteBest, 0, 3)
        var worst = -1
        var worstResidual = gate
        for (c in 0 until k) {
            val r = residualAt(stations[voteStation[c]], voteSlot[c], voteBest)
            if (r > worstResidual) {
                worstResidual = r
                worst = c
            }
        }
        if (worst < 0) {
            // every ray agrees after all: the adjustment had not brought the point home
            System.arraycopy(voteBest, 0, x, 3 * led, 3)
            return false
        }
        stations[voteStation[worst]].bad[voteSlot[worst]] = true
        return true
    }

    /**
     * The number of the [k] gathered rays that pass the point where rays [a] and [b] meet (left in votePoint,
     * the sum of their squared residuals in voteSum); 0 when the two pass each other by more than the gate, -1
     * when they are too parallel to be intersected.
     */
    private fun support(a: Int, b: Int, k: Int): Int {
        System.arraycopy(rayCs, 3 * a, pairCs, 0, 3)
        System.arraycopy(rayDs, 3 * a, pairDs, 0, 3)
        System.arraycopy(rayCs, 3 * b, pairCs, 3, 3)
        System.arraycopy(rayDs, 3 * b, pairDs, 3, 3)
        if (!triangulator.triangulate(pairCs, pairDs, 2, votePoint, 0)) return -1
        val ra = residualAt(stations[voteStation[a]], voteSlot[a], votePoint)
        val rb = residualAt(stations[voteStation[b]], voteSlot[b], votePoint)
        // the gap between the two rays is shared between the two residuals
        if (!(ra + rb <= gate)) return 0
        var count = 2
        var sum = ra * ra + rb * rb
        for (c in 0 until k) {
            if (c == a || c == b) continue
            val r = residualAt(stations[voteStation[c]], voteSlot[c], votePoint)
            if (r <= gate) {
                count++
                sum += r * r
            }
        }
        voteSum = sum
        return count
    }

    private fun dispute(led: Int): Boolean {
        lock[led] = ONE_RAY
        setUnknown(led)
        return true
    }

    /**
     * The fallback for a LED whose rays are too parallel to vote in pairs: its observation with the largest
     * residual in the last adjustment is dropped.
     */
    private fun dropWorstOfLastAdjustment(led: Int): Boolean {
        var worst = -1
        for (i in 0 until lastCount) {
            if (stations[lastStation[i]].led[lastSlot[i]] != led || lastResidual[i] <= gate) continue
            if (worst < 0 || lastResidual[i] > lastResidual[worst]) worst = i
        }
        if (worst < 0) return false
        stations[lastStation[worst]].bad[lastSlot[worst]] = true
        return true
    }

    /**
     * Norm of the weighted reprojection residual of an observation against the position at [po] of [p], pixels;
     * infinite behind the camera.
     */
    private fun residualAt(s: Station, i: Int, p: DoubleArray, po: Int = 0): Double {
        val r = s.r
        val wx = p[po]
        val wy = p[po + 1]
        val wz = p[po + 2]
        val pz = r[6] * wx + r[7] * wy + r[8] * wz + s.t[2]
        if (!(pz > MIN_DEPTH)) return Double.POSITIVE_INFINITY
        val px = r[0] * wx + r[1] * wy + r[2] * wz + s.t[0]
        val py = r[3] * wx + r[4] * wy + r[5] * wz + s.t[1]
        val du = focal * px / pz - s.u[i]
        val dv = focal * py / pz - s.v[i]
        return sqrt(du * du + dv * dv) * s.weight[i]
    }

    /**
     * The two-view start. Pairs are tried by decreasing number of shared LEDs; every yaw candidate of a pair is
     * triangulated and adjusted, and the pair is taken when a candidate reaches [MIN_START_PARALLAX_DEG] of
     * median triangulation angle (the candidate with the smallest robust cost among those that do). Without the
     * parallax condition the pair with the most shared LEDs wins, which is a station shot twice from one spot.
     */
    fun start(): Boolean {
        val m = stations.size
        val pairs = ArrayList<IntArray>()
        for (a in 0 until m) for (b in a + 1 until m) {
            val shared = sharedSolid(stations[a], stations[b])
            if (shared >= MIN_SHARED) pairs += intArrayOf(shared, a, b)
        }
        sawOverlap = pairs.isNotEmpty()
        pairs.sortWith(compareBy<IntArray> { -it[0] }.thenBy { it[1] }.thenBy { it[2] })
        val ca = DoubleArray(3)
        val cb = DoubleArray(3)
        val angles = DoubleArray(ledCount)
        for (pair in pairs) {
            val shared = pair[0]
            val sa = stations[pair[1]]
            val sb = stations[pair[2]]
            attached.clear()
            attached += pair[1]
            // A^T: the world is the levelled frame of this station
            for (i in 0 until 3) for (j in 0 until 3) sa.r[3 * i + j] = sa.level[3 * j + i]
            sa.t.fill(0.0)
            val search = rows(sb) ?: continue
            attached += pair[2]
            var bestScore = Double.POSITIVE_INFINITY
            var bestR: DoubleArray? = null
            var bestT: DoubleArray? = null
            var bestX: DoubleArray? = null
            for (cand in search.search(START_STEP_DEG, START_CANDIDATES)) {
                if (cand.cost >= 1.0) continue
                setPose(sb, cand.phi, cand.tau)
                java.util.Arrays.fill(x, Double.NaN)
                retriangulate(onlyNew = false)
                if (knownCount() < max(MIN_SHARED.toDouble(), 0.6 * shared)) continue
                adjust(reject = false, trim = true)
                sa.center(ca, 0)
                sb.center(cb, 0)
                var k = 0
                for (j in 0 until ledCount) {
                    if (!known(j)) continue
                    angles[k++] = angleDeg(x, 3 * j, ca, cb)
                }
                val parallax = LinAlg.median(angles, k)
                if (parallax >= MIN_START_PARALLAX_DEG && lastScore < bestScore) {
                    bestScore = lastScore
                    bestR = sb.r.copyOf()
                    bestT = sb.t.copyOf()
                    bestX = x.copyOf()
                }
            }
            if (bestR != null && bestT != null && bestX != null) {
                System.arraycopy(bestR, 0, sb.r, 0, 9)
                System.arraycopy(bestT, 0, sb.t, 0, 3)
                System.arraycopy(bestX, 0, x, 0, x.size)
                sa.registered = true
                sb.registered = true
                return true
            }
        }
        attached.clear()
        java.util.Arrays.fill(x, Double.NaN)
        return false
    }

    /** The angle at point [p] of [x] between the directions to two camera centres, degrees. */
    private fun angleDeg(x: DoubleArray, p: Int, ca: DoubleArray, cb: DoubleArray): Double {
        val ax = x[p] - ca[0]
        val ay = x[p + 1] - ca[1]
        val az = x[p + 2] - ca[2]
        val bx = x[p] - cb[0]
        val by = x[p + 1] - cb[1]
        val bz = x[p + 2] - cb[2]
        val c = (ax * bx + ay * by + az * bz) / sqrt((ax * ax + ay * ay + az * az) * (bx * bx + by * by + bz * bz))
        return Math.toDegrees(acos(c.coerceIn(-1.0, 1.0)))
    }

    /**
     * Attaches the remaining stations, always the one that shares the most LEDs with the model first. A station
     * whose pose is not determined yet (its rows come from what is effectively one station, so the scale is
     * free) or that does not hold after the adjustment is put back and tried again after the next success.
     */
    fun attachAll() {
        val rest = ArrayList<Int>()
        for (s in stations.indices) if (!stations[s].registered) rest += s
        val seenByModel = IntArray(ledCount)
        var progress = true
        while (rest.isNotEmpty() && progress) {
            progress = false
            java.util.Arrays.fill(seenByModel, 0)
            for (a in attached) {
                val s = stations[a]
                for (i in 0 until s.size) if (solid(s, i)) seenByModel[s.led[i]]++
            }
            // shared LEDs, and those shared with two or more registered stations as the tie-breaker
            val shared = IntArray(stations.size)
            val tied = IntArray(stations.size)
            for (k in rest) {
                val s = stations[k]
                for (i in 0 until s.size) {
                    if (!solid(s, i)) continue
                    if (seenByModel[s.led[i]] >= 1) shared[k]++
                    if (seenByModel[s.led[i]] >= 2) tied[k]++
                }
            }
            val order = rest.sortedWith(compareBy<Int> { -shared[it] }.thenBy { -tied[it] }.thenBy { it })
            for (k in order) {
                if (shared[k] < MIN_SHARED) break
                if (tryAttach(stations[k], shared[k])) {
                    stations[k].registered = true
                    rest.remove(k)
                    progress = true
                    break
                }
            }
        }
    }

    /**
     * Poses a station by the yaw search against everything registered and keeps the first of its candidates that
     * holds after the adjustment. The candidates are tried by increasing cost because the cheapest one is not
     * always right: an accelerometer that is 1.5 degrees off at each of two stations tilts the coplanarity rows,
     * and a candidate far from the true yaw can then fit them better than the true one (seen with three stations
     * 30 degrees apart: the true yaw cost 0.029, a wrong one 34 degrees away 0.009, the second candidate, 8
     * degrees off, converged). On success the station is the last entry of [attached].
     */
    private fun tryAttach(s: Station, shared: Int): Boolean {
        val search = rows(s) ?: return false
        val savedX = x.copyOf()
        val savedFocal = focal
        val savedR = attached.map { stations[it].r.copyOf() }
        val savedT = attached.map { stations[it].t.copyOf() }
        for (cand in search.search(ATTACH_STEP_DEG, ATTACH_CANDIDATES)) {
            // a translation that is not determined (rows from what is in effect one station) or no fit at all
            if (cand.cond < MIN_CONDITION || cand.cost > MAX_ATTACH_COST) continue
            if (holdsAt(s, shared, cand)) return true
            attached.removeAt(attached.size - 1)
            System.arraycopy(savedX, 0, x, 0, x.size)
            focal = savedFocal
            for ((i, a) in attached.withIndex()) {
                System.arraycopy(savedR[i], 0, stations[a].r, 0, 9)
                System.arraycopy(savedT[i], 0, stations[a].t, 0, 3)
            }
        }
        return false
    }

    /**
     * Adds the station to [attached] at the candidate pose, triangulates what it adds and adjusts. True when the
     * station agrees with the model it joined; the caller undoes all of it otherwise.
     */
    private fun holdsAt(s: Station, shared: Int, cand: YawCandidate): Boolean {
        setPose(s, cand.phi, cand.tau)
        attached += s.inputIndex
        retriangulate(onlyNew = true)
        var observations = 0
        for (i in 0 until s.size) if (used(s, i)) observations++
        if (observations < max(MIN_ATTACH_OBSERVATIONS.toDouble(), 0.5 * shared)) return false
        adjust(reject = false, trim = true)
        // most of its observations within the gate, and its typical residual not far above everybody's
        val mine = DoubleArray(lastCount)
        val all = DoubleArray(lastCount)
        var k = 0
        var inliers = 0
        for (i in 0 until lastCount) {
            all[i] = lastResidual[i]
            if (lastStation[i] != s.inputIndex) continue
            mine[k++] = lastResidual[i]
            if (lastResidual[i] < gate) inliers++
        }
        if (k < MIN_ATTACH_OBSERVATIONS || inliers < MIN_INLIER_SHARE * k) return false
        return LinAlg.median(mine, k) <= 3.0 * max(1.0, LinAlg.median(all, lastCount))
    }

    /**
     * After the last station: the ambiguous observations join, outliers are dropped round by round, and the LEDs
     * are triangulated again from what is left.
     */
    fun rejectOutliers() {
        useAmbiguous = true
        for (round in 0 until OUTLIER_ROUNDS) {
            val changed = adjust(reject = true)
            if (changed == 0) {
                // nothing changed: keep the adjusted positions, only pick up LEDs the better poses now allow
                retriangulate(onlyNew = true)
                break
            }
            retriangulate(onlyNew = false)
        }
    }

    /**
     * The last adjustment, after the filters have taken out what they found. A position that fewer than two of
     * its observations agree with is no triangulation (the rounds of [rejectOutliers] ran out, or the LED came
     * in after them): it goes the way of every LED whose rays do not meet.
     */
    fun finish() {
        adjust(reject = false)
        val agreeing = IntArray(ledCount)
        for (i in 0 until lastCount) {
            if (lastResidual[i] <= gate) agreeing[stations[lastStation[i]].led[lastSlot[i]]]++
        }
        for (j in 0 until ledCount) if (known(j) && agreeing[j] < 2) dispute(j)
    }

    /** Number of observations the position of a LED rests on. */
    fun views(led: Int): Int {
        var n = 0
        for (a in attached) {
            val s = stations[a]
            val i = s.slot[led]
            if (i >= 0 && used(s, i)) n++
        }
        return n
    }

    companion object {
        const val FREE: Byte = 0

        /**
         * A LED whose rays do not make a position that can be trusted (two views that broke the wire rule, or
         * rays of which no two meet): it is not triangulated, the ray that suits the wire best places it as a
         * single view.
         */
        const val ONE_RAY: Byte = 1

        /** a LED whose position is wrong although its views agree (a mirror image): no observation of it is used */
        const val REJECTED: Byte = 2

        /** fewer shared LEDs let wrong poses in (measured on the prototype with 6) */
        const val MIN_SHARED = 8
        const val MIN_START_PARALLAX_DEG = 15.0
        const val START_STEP_DEG = 1.0
        const val START_CANDIDATES = 3

        /**
         * The grid of the prototype's attachment. One degree, as for the start, attached no more stations on the
         * test scenes (the refinement goes to a tenth of the step either way) and took twice the time of the
         * search, which runs against every registered station after every new one.
         */
        const val ATTACH_STEP_DEG = 2.0
        const val ATTACH_CANDIDATES = 3

        /** lambda_min / lambda_max of the translation system: below, its rows are in effect from one station */
        const val MIN_CONDITION = 1e-4

        /** median angular epipolar error, radians, above which the yaw search found no pose */
        const val MAX_ATTACH_COST = 0.03
        const val MIN_ATTACH_OBSERVATIONS = 6
        const val MIN_INLIER_SHARE = 0.6
        const val MIN_STATIONS_FOR_FOCAL = 3
        const val OUTLIER_ROUNDS = 6
        const val MIN_GATE = 4.0

        /** in units of the start baseline; a point nearer to a camera than this is not an observation of it */
        const val MIN_DEPTH = 1e-3
    }
}
