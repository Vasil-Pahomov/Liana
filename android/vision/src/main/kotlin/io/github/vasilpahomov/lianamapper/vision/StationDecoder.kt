package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.DecodeOptions
import io.github.vasilpahomov.lianamapper.base.model.FrameFeedback
import io.github.vasilpahomov.lianamapper.base.model.FrameRole
import io.github.vasilpahomov.lianamapper.base.model.FrameVerdict
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.StationDecodeResult
import io.github.vasilpahomov.lianamapper.base.model.StationDecoder
import io.github.vasilpahomov.lianamapper.base.model.StationDecoderFactory
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The decoder of docs/mapping.md, section 6. */
class DefaultStationDecoderFactory : StationDecoderFactory {
    override fun create(ledCount: Int, options: DecodeOptions): StationDecoder = StreamingStationDecoder(ledCount, options)
}

/**
 * Decodes one station frame by frame.
 *
 * All arithmetic is in linear light (luma through the inverse sRGB table). The first two frames give the
 * reference: D = ALL - NONE, the spots (local maxima of the smoothed D) and the lit area ("mask": the pixels
 * where D is clearly above the noise). Every later frame is registered to the reference by its spots and
 * sampled at the mask pixels; nothing else of a frame is kept. A pattern and its complement give one bit of
 * every mask pixel, with a validity test; pixels whose bits are all valid carry the code of a LED. A frame that
 * does not look like the pattern it should show, or that cannot be registered, is answered with RETRY; so is a
 * reference whose dark frame shows the LEDs as well (the dark frame was stale and cannot be taken again, so
 * that station ends with FRAME_TIMING once the retries are used up).
 *
 * Lights of the room (a lamp, a window, a standby light) are in every frame. Moved by the hand against the dark
 * frame, they leave spots along their edges whose place depends on how far each frame is from the dark frame,
 * not on the garland. Spots that the dark frame shows as well, under one shift for all, are taken for such
 * lights: they stay out of the registration and of the statistics of the spots, and their pixels out of the mask.
 */
internal class StreamingStationDecoder(
    override val ledCount: Int,
    private val options: DecodeOptions,
) : StationDecoder {

    private val plan = CodingPlan(ledCount)
    private val patterns = plan.patterns
    private val lut = Srgb.toLinear

    private var position = 0
    private var aborted: StationProblem? = null
    private var retriesInRow = 0
    private var staleRetries = 0
    private var retriedFrames = 0
    private var decoded: StationDecodeResult? = null

    private var width = 0
    private var height = 0
    private var backgroundLevel = 0.0

    /** the NONE frame; the only whole frame that is kept */
    private var none = ByteArray(0)
    private var scanner: SpotScanner? = null

    /** the spots of the reference that are the garland; those of the room lights are in [roomX], [roomY] */
    private var spots: ReferenceSpots? = null
    private var registrar: Registrar? = null

    /** spots of the reference that the NONE frame shows as well: lights of the room, not of the garland */
    private var roomX = FloatArray(0)
    private var roomY = FloatArray(0)

    /** where the NONE frame shows each of those spots, rounded: this far from where the reference shows it */
    private var roomSpotDx = IntArray(0)
    private var roomSpotDy = IntArray(0)

    /** where the NONE frame shows the room lights of the reference as a whole */
    private var roomShiftX = 0.0
    private var roomShiftY = 0.0

    /** [roomShiftX], [roomShiftY] rounded */
    private var roomDx = 0
    private var roomDy = 0

    /** the shift at which the last [looksLikeDarkFrame] that said yes found the dark frame like the lit one */
    private var matchX = 0.0
    private var matchY = 0.0

    /** the reference has enough spots of room lights for their pixels to be looked for and left out of the mask */
    private var roomLights = false

    // the test for room lights: where a spot is in its frame and where the NONE frame would show it
    private var testX = IntArray(0)
    private var testY = IntArray(0)
    private var darkX = IntArray(0)
    private var darkY = IntArray(0)
    private var candidate = IntArray(0)
    private var needed = FloatArray(0)
    private var darkFloor = FloatArray(0)
    private var shown = BooleanArray(0)
    private var testedCount = 0
    private var shownCount = 0

    /** of [shownCount], the spots at which NONE shows the edge of a light larger than a LED */
    private var edgeCount = 0

    /** the spots of the frame being examined that are not room lights */
    private var spotX = FloatArray(0)
    private var spotY = FloatArray(0)
    private var enter = IntArray(0)
    private var threshold = 0f

    // the mask, in raster order
    private var maskCount = 0
    private var maskIndex = IntArray(0)
    private var maskX = ShortArray(0)
    private var maskY = ShortArray(0)

    /** D at the mask pixels */
    private var maskD = FloatArray(0)

    /** the NONE frame at the mask pixels, linear light */
    private var maskNone = FloatArray(0)
    private var boxX0 = 0
    private var boxY0 = 0
    private var boxX1 = 0
    private var boxY1 = 0

    // what the pairs have told about every mask pixel so far
    private var code = IntArray(0)
    private var valid = BooleanArray(0)

    /** samples of the last accepted frame and of the frame being examined, background removed */
    private var previous = FloatArray(0)
    private var current = FloatArray(0)
    private var previousSpots = 0

    /** the last pattern was accepted although it looked like the frame before it (the stale test is soft) */
    private var suspectPattern = false

    /** reference -> last accepted frame */
    private var transform = Affine.IDENTITY

    private var maxShift = 0.0
    private var worstResidual = 0.0
    private var worstBoth = 0.0
    private var worstNeither = 0.0
    private var drift = 0.0
    private var bothShare = 0.0
    private var neitherShare = 0.0

    override val framesDone: Int get() = position
    override val framesTotal: Int get() = patterns.size

    override fun currentPattern(): LedPattern? = if (aborted != null || position >= patterns.size) null else patterns[position]

    override fun submit(frame: LumaFrame): FrameFeedback {
        val pattern = currentPattern() ?: throw IllegalStateException("the sequence is over")
        if (position == 0) return acceptDark(frame)
        require(frame.width == width && frame.height == height) {
            "frame ${frame.width}x${frame.height} in a station of ${width}x$height frames"
        }
        return if (position == 1) submitReference(frame) else submitCoded(frame, pattern)
    }

    override fun result(): StationDecodeResult {
        decoded?.let { return it }
        check(currentPattern() == null) { "the sequence is not over: $position of ${patterns.size} frames" }
        val problem = aborted
        // what the reference frame shows about the conditions is worth knowing after an abort as well: an
        // overexposed garland that could not be registered needs a lower level, not only a steadier hand
        val result = if (problem != null) StationDecodeResult(emptyList(), diagnostics(listOf(problem) + conditions())) else decode()
        decoded = result
        release()
        return result
    }

    // ------------------------------------------------------------------------------------------ the frames

    /** NONE: nothing to check it against; a NONE that still shows LEDs comes out as a reference without spots. */
    private fun acceptDark(frame: LumaFrame): FrameFeedback {
        width = frame.width
        height = frame.height
        // the caller may reuse the buffer of the frame
        none = frame.data.copyOf()
        backgroundLevel = SpotAnalysis.medianLuma(none, width, height)
        scanner = SpotScanner(width, height)
        position = 1
        return FrameFeedback(FrameVerdict.ACCEPTED)
    }

    private fun submitReference(frame: LumaFrame): FrameFeedback {
        val scanner = scanner!!
        val all = SpotAnalysis.scanReference(scanner, frame.data, none, ledCount)
        var found = all
        var room = 0
        if (all.count >= min(MIN_SPOTS, ledCount)) {
            ensureTestCapacity(all.count)
            for (s in 0 until all.count) {
                testX[s] = all.index[s] % width
                testY[s] = all.index[s] / width
                darkX[s] = testX[s]
                darkY[s] = testY[s]
            }
            showDarkLight(frame.data, all.count)
            // A LED is a small bump in a dark frame that was taken too early; the edge of a lamp or a window is
            // no LED, however many spots it leaves along it, and has no say here.
            val bumps = testedCount - edgeCount
            if (bumps > 0 && shownCount - edgeCount >= STALE_DARK_SPOT_SHARE * bumps) {
                // the reference must show the LEDs where the dark frame shows none: this one was taken before the
                // garland went dark, and every difference against it is meaningless
                scanner.clear()
                return reject(StationProblem.FRAME_TIMING, all.count, 0.0)
            }
            // The few spots the dark frame shows are lights of the room that the hand moved between the two
            // frames: the edge of a lamp or a window, a standby light. They are no LEDs, and where they show in a
            // frame depends on how far it is from the dark frame, not on the garland: they stay out of the
            // registration and out of what the spots say about the station. The vote above only asks that the
            // dark frame be lit near enough; a LED that happens to have another light beside it at that offset
            // passes it too, so a spot counts as a room light only where the dark frame, moved by the shift fitted
            // to all of them (give or take a pixel), really looks like the lit one.
            if (shownCount > 0) {
                refineRoomShift(frame.data, all.count)
                roomX = FloatArray(shownCount)
                roomY = FloatArray(shownCount)
                roomSpotDx = IntArray(shownCount)
                roomSpotDy = IntArray(shownCount)
                for (s in 0 until all.count) {
                    if (!shown[s]) continue
                    if (!looksLikeDarkFrame(frame.data, testX[s], testY[s])) {
                        shown[s] = false
                        continue
                    }
                    roomX[room] = all.x[s]
                    roomY[room] = all.y[s]
                    roomSpotDx[room] = matchX.roundToInt()
                    roomSpotDy[room] = matchY.roundToInt()
                    room++
                }
            }
            roomX = roomX.copyOf(room)
            roomY = roomY.copyOf(room)
            roomSpotDx = roomSpotDx.copyOf(room)
            roomSpotDy = roomSpotDy.copyOf(room)
            found = all.without(shown)
        }
        // A lone room light leaves a handful of pixels; and a spot that passed for one may be a LED with a light of
        // its size beside it, whose pixels should stay.
        roomLights = room >= MIN_ROOM_SPOTS
        if (room == 0) {
            // no room light in the reference: the frames look for them where the dark frame is
            roomX = FloatArray(0)
            roomY = FloatArray(0)
            roomShiftX = 0.0
            roomShiftY = 0.0
            roomDx = 0
            roomDy = 0
        }
        if (found.count < min(MIN_SPOTS, ledCount)) {
            // The LEDs have not lit up yet (a stale frame: the next one will do), or there is no garland in the
            // picture - or the dark frame was the stale one and shows the garland as lit as this one does
            scanner.clear()
            val stale = retriesInRow >= options.maxRetries && darkFrameWasLit(scanner, frame.data)
            return reject(if (stale) StationProblem.FRAME_TIMING else StationProblem.NO_LEDS_FOUND, found.count, 0.0)
        }
        buildMask(scanner, found)
        scanner.clear()
        if (maskCount == 0) return reject(StationProblem.NO_LEDS_FOUND, found.count, 0.0)
        spots = found
        threshold = found.threshold
        enter = SpotScanner.enterTable(threshold)
        registrar = Registrar(width, height, found.x, found.y, found.count)
        previousSpots = found.count
        accepted()
        return FrameFeedback(FrameVerdict.ACCEPTED, found.count, 0.0)
    }

    /**
     * Whether the NONE frame shows the garland lit: in a dark room both it and the ALL frame have spots of their
     * own against a flat frame at the level of the room. Only asked before the station is given up. In a bright
     * room lamps and windows look the same, so there the answer is no and the station ends with NO_LEDS_FOUND.
     */
    private fun darkFrameWasLit(scanner: SpotScanner, all: ByteArray): Boolean {
        if (backgroundLevel >= BRIGHT_BACKGROUND_LUMA) return false
        val flat = ByteArray(width * height)
        flat.fill(backgroundLevel.roundToInt().toByte())
        val inDark = SpotAnalysis.scanReference(scanner, none, flat, ledCount).count
        scanner.clear()
        val inLit = SpotAnalysis.scanReference(scanner, all, flat, ledCount).count
        scanner.clear()
        val enough = max(MIN_SPOTS.toDouble(), LIT_DARK_FRAME_SHARE * ledCount)
        return inDark >= enough && inLit >= enough
    }

    /**
     * Which of the [n] spots at ([testX], [testY]) of [frame] the NONE frame shows as well: under one shift (the
     * hand moves the whole picture between two frames, by up to [BUMP_REACH] pixels from where ([darkX], [darkY])
     * expects it) NONE rises there to a fair share of what [frame] rises at the spot. A lamp or a window behind a
     * LED is flat at the scale of a spot and does not count. Sets [shown] for the shift that shows the most spots,
     * [shownCount], [edgeCount] (of those, the edges of larger lights) and [testedCount]: the spots that rise at
     * all.
     *
     * Shown at most of the spots, the dark frame was stale. Shown at a few, those are lights of the room (a lamp,
     * a window, another chain of lights). They may stand next to any LED, but not next to most of the LEDs at one
     * and the same offset; taking the nearest light around each spot instead made a tree with a second chain of
     * lights on it look like a stale dark frame at every station.
     */
    private fun showDarkLight(frame: ByteArray, n: Int) {
        var tested = 0
        var candidates = 0
        for (s in 0 until n) {
            shown[s] = false
            val x = testX[s]
            val y = testY[s]
            val rise = peak(frame, x, y, 1) - ringFloor(frame, x, y)
            if (!(rise > 0f)) continue
            tested++
            val need = DARK_BUMP_SHARE * rise
            val floor = ringFloor(none, darkX[s], darkY[s])
            // A spot at which the dark frame rises nowhere within reach is not shown under any shift; in a
            // properly dark frame that is every spot, and the search below is left out.
            if (peak(none, darkX[s], darkY[s], BUMP_REACH + 1) - floor < need) continue
            candidate[candidates] = s
            needed[candidates] = need
            darkFloor[candidates] = floor
            candidates++
        }
        var best = 0
        var bestDx = 0
        var bestDy = 0
        if (candidates > 0) {
            for (dy in -BUMP_REACH..BUMP_REACH) {
                for (dx in -BUMP_REACH..BUMP_REACH) {
                    var count = 0
                    for (k in 0 until candidates) if (shownAt(candidate[k], dx, dy, k)) count++
                    // among equal counts the smaller motion
                    if (count > best || (count == best && count > 0 && dx * dx + dy * dy < bestDx * bestDx + bestDy * bestDy)) {
                        best = count
                        bestDx = dx
                        bestDy = dy
                    }
                }
            }
        }
        var edges = 0
        if (best > 0) {
            for (k in 0 until candidates) {
                val s = candidate[k]
                if (!shownAt(s, bestDx, bestDy, k)) continue
                shown[s] = true
                if (isEdge(darkX[s] + bestDx, darkY[s] + bestDy, darkFloor[k])) edges++
            }
        }
        testedCount = tested
        shownCount = best
        edgeCount = edges
    }

    /**
     * Sets [roomShiftX], [roomShiftY] and, rounded, [roomDx], [roomDy]: the shift under which NONE shows the
     * [shown] ones of the [n] spots of [all] best. The vote of [showDarkLight] only asks that NONE be lit near
     * enough, which along an edge or into a lamp holds for many shifts, and among those it takes the smallest;
     * here the shift is the one with the least mean absolute difference between ALL and moved NONE on the squares
     * of [ROOM_PATCH] pixels around the spots: first to the pixel, then to a quarter of it (NONE bilinear).
     */
    private fun refineRoomShift(all: ByteArray, n: Int) {
        var room = 0
        for (s in 0 until n) if (shown[s]) room++
        val stride = max(1, (room + MAX_ROOM_PATCHES - 1) / MAX_ROOM_PATCHES)
        var best = Double.MAX_VALUE
        var bestDx = 0
        var bestDy = 0
        for (dy in -BUMP_REACH..BUMP_REACH) {
            for (dx in -BUMP_REACH..BUMP_REACH) {
                var sum = 0.0
                var terms = 0
                var k = 0
                for (s in 0 until n) {
                    if (!shown[s] || k++ % stride != 0) continue
                    for (y in testY[s] - ROOM_PATCH..testY[s] + ROOM_PATCH) {
                        if (y !in 0 until height || y + dy !in 0 until height) continue
                        for (x in testX[s] - ROOM_PATCH..testX[s] + ROOM_PATCH) {
                            if (x !in 0 until width || x + dx !in 0 until width) continue
                            sum += abs(lut[all[y * width + x].toInt() and 0xFF] - lut[none[(y + dy) * width + x + dx].toInt() and 0xFF])
                            terms++
                        }
                    }
                }
                if (terms == 0) continue
                val mean = sum / terms
                if (mean < best || (mean == best && dx * dx + dy * dy < bestDx * bestDx + bestDy * bestDy)) {
                    best = mean
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        roomShiftX = bestDx.toDouble()
        roomShiftY = bestDy.toDouble()
        best = Double.MAX_VALUE
        for (j in -3..3) {
            for (i in -3..3) {
                val sx = bestDx + 0.25 * i
                val sy = bestDy + 0.25 * j
                var sum = 0.0
                var terms = 0
                var k = 0
                for (s in 0 until n) {
                    if (!shown[s] || k++ % stride != 0) continue
                    for (y in testY[s] - ROOM_PATCH..testY[s] + ROOM_PATCH) {
                        for (x in testX[s] - ROOM_PATCH..testX[s] + ROOM_PATCH) {
                            if (x !in 0 until width || y !in 0 until height) continue
                            sum += abs(lut[all[y * width + x].toInt() and 0xFF] - bilinear(none, x + sx, y + sy))
                            terms++
                        }
                    }
                }
                if (terms > 0 && sum / terms < best) {
                    best = sum / terms
                    roomShiftX = sx
                    roomShiftY = sy
                }
            }
        }
        roomDx = roomShiftX.roundToInt()
        roomDy = roomShiftY.roundToInt()
    }

    /**
     * Whether NONE, moved by the shift of the room lights, looks like [all] on the square of [ROOM_PATCH] pixels
     * around ([x], [y]): it differs by less than [ROOM_MISMATCH] of the light [all] has there above the darkest
     * pixel [BUMP_RING] away. The edge of a lamp the hand moved does, to the noise; a LED with another light
     * beside it does not, unless that light is as bright as the LED and as small. The shift may differ from the
     * fitted one by up to a pixel, in quarters: the roll of the hand moves the two sides of the picture apart.
     * The shift that did it goes to [matchX], [matchY].
     */
    private fun looksLikeDarkFrame(all: ByteArray, x: Int, y: Int): Boolean {
        val floor = ringFloor(all, x, y)
        var light = 0f
        for (yy in max(0, y - ROOM_PATCH)..min(height - 1, y + ROOM_PATCH)) {
            for (xx in max(0, x - ROOM_PATCH)..min(width - 1, x + ROOM_PATCH)) light += max(0f, lut[all[yy * width + xx].toInt() and 0xFF] - floor)
        }
        if (!(light > 0f)) return false
        val limit = ROOM_MISMATCH * light
        // the fitted shift first, then outwards
        for (ring in 0..4) {
            for (j in -ring..ring) {
                for (i in -ring..ring) {
                    if (max(abs(i), abs(j)) != ring) continue
                    val sx = roomShiftX + 0.25 * i
                    val sy = roomShiftY + 0.25 * j
                    if (mismatch(all, x, y, sx, sy) <= limit) {
                        matchX = sx
                        matchY = sy
                        return true
                    }
                }
            }
        }
        return false
    }

    /** Sum over the square of [ROOM_PATCH] pixels around ([x], [y]) of |[all] - NONE moved by ([sx], [sy])|. */
    private fun mismatch(all: ByteArray, x: Int, y: Int, sx: Double, sy: Double): Float {
        var sum = 0f
        for (yy in max(0, y - ROOM_PATCH)..min(height - 1, y + ROOM_PATCH)) {
            for (xx in max(0, x - ROOM_PATCH)..min(width - 1, x + ROOM_PATCH)) {
                sum += abs(lut[all[yy * width + xx].toInt() and 0xFF] - bilinear(none, xx + sx, yy + sy))
            }
        }
        return sum
    }

    /** [frame] in linear light at ([x], [y]), bilinear; beyond the border, the border. */
    private fun bilinear(frame: ByteArray, x: Double, y: Double): Float {
        val cx = x.coerceIn(0.0, width - 1.0)
        val cy = y.coerceIn(0.0, height - 1.0)
        val x0 = min(cx.toInt(), max(0, width - 2))
        val y0 = min(cy.toInt(), max(0, height - 2))
        val fx = (cx - x0).toFloat()
        val fy = (cy - y0).toFloat()
        val i = y0 * width + x0
        val top = lut[frame[i].toInt() and 0xFF] * (1 - fx) + lut[frame[i + 1].toInt() and 0xFF] * fx
        val bottom = lut[frame[i + width].toInt() and 0xFF] * (1 - fx) + lut[frame[i + width + 1].toInt() and 0xFF] * fx
        return top * (1 - fy) + bottom * fy
    }

    /**
     * Whether NONE at ([x], [y]) is the edge of a light larger than a LED rather than a bump of its own: at least
     * [EDGE_RING_SHARE] of the square [EDGE_RING] pixels around is at half of its rise above [floor] or brighter.
     * Around a LED that is only where a neighbouring LED stands.
     */
    private fun isEdge(x: Int, y: Int, floor: Float): Boolean {
        val half = floor + 0.5f * (peak(none, x, y, 1) - floor)
        var inside = 0
        var bright = 0
        fun ring(xx: Int, yy: Int) {
            if (xx !in 0 until width || yy !in 0 until height) return
            inside++
            if (lut[none[yy * width + xx].toInt() and 0xFF] >= half) bright++
        }
        for (d in -EDGE_RING until EDGE_RING) {
            ring(x + d, y - EDGE_RING)
            ring(x + EDGE_RING, y + d)
            ring(x - d, y + EDGE_RING)
            ring(x - EDGE_RING, y - d)
        }
        return inside > 0 && bright >= EDGE_RING_SHARE * inside
    }

    /**
     * For every cell of [ROOM_CELL] pixels: the room-light spot nearest to its middle among those in the cell and
     * in the cells around it, -1 for none.
     */
    private fun roomCells(): IntArray {
        val cellsX = width / ROOM_CELL + 1
        val cellsY = height / ROOM_CELL + 1
        val cells = IntArray(cellsX * cellsY) { -1 }
        val best = FloatArray(cells.size) { Float.MAX_VALUE }
        for (k in roomX.indices) {
            val cx = (roomX[k] / ROOM_CELL).toInt()
            val cy = (roomY[k] / ROOM_CELL).toInt()
            for (y in max(0, cy - 1)..min(cellsY - 1, cy + 1)) {
                for (x in max(0, cx - 1)..min(cellsX - 1, cx + 1)) {
                    val dx = (x + 0.5f) * ROOM_CELL - roomX[k]
                    val dy = (y + 0.5f) * ROOM_CELL - roomY[k]
                    val d = dx * dx + dy * dy
                    if (d < best[y * cellsX + x]) {
                        best[y * cellsX + x] = d
                        cells[y * cellsX + x] = k
                    }
                }
            }
        }
        return cells
    }

    /**
     * Whether pixel [i] of the reference, rising [d] above NONE, is lit by a room light rather than by the
     * garland: NONE, moved as it shows the room light of spot [k] nearby (or, with -1, the room lights as a
     * whole), explains at least half of that rise there. The edge of a lamp moved by the hand is all such pixels;
     * a LED in front of a lamp is not, the lamp is in both frames.
     */
    private fun isRoomLit(i: Int, d: Float, k: Int): Boolean {
        val x = i % width + (if (k >= 0) roomSpotDx[k] else roomDx)
        val y = i / width + (if (k >= 0) roomSpotDy[k] else roomDy)
        if (x !in 0 until width || y !in 0 until height) return false
        return peak(none, x, y, 1) - lut[none[i].toInt() and 0xFF] >= ROOM_PIXEL_SHARE * d
    }

    /** Whether NONE, moved by ([dx], [dy]), rises at spot [s], candidate [k] of [showDarkLight], as far as it needs to. */
    private fun shownAt(s: Int, dx: Int, dy: Int, k: Int): Boolean {
        val x = darkX[s] + dx
        val y = darkY[s] + dy
        return x in 0 until width && y in 0 until height && peak(none, x, y, 1) - darkFloor[k] >= needed[k]
    }

    private fun ensureTestCapacity(n: Int) {
        if (testX.size >= n) return
        val size = max(n, 2 * testX.size)
        testX = IntArray(size)
        testY = IntArray(size)
        darkX = IntArray(size)
        darkY = IntArray(size)
        candidate = IntArray(size)
        needed = FloatArray(size)
        darkFloor = FloatArray(size)
        shown = BooleanArray(size)
        spotX = FloatArray(size)
        spotY = FloatArray(size)
    }

    /**
     * Sets the room lights among the spots of the last scan of [frame] aside; the others go to [spotX], [spotY],
     * and their number is returned. A room light of the frame is where the NONE frame shows it: at the point of
     * the reference the last accepted frame puts it on, moved as the room lights of the reference are moved in the
     * NONE frame, give or take the motion since.
     */
    private fun withoutRoomLights(frame: ByteArray, scanner: SpotScanner): Int {
        val n = scanner.peakCount
        ensureTestCapacity(n)
        val t = transform
        for (k in 0 until n) {
            val i = scanner.peakIndex[k]
            testX[k] = i % width
            testY[k] = i / width
            val px = scanner.peakX[k].toDouble()
            val py = scanner.peakY[k].toDouble()
            darkX[k] = (t.inverseX(px, py) + roomDx).roundToInt()
            darkY[k] = (t.inverseY(px, py) + roomDy).roundToInt()
        }
        showDarkLight(frame, n)
        var m = 0
        for (k in 0 until n) {
            if (shown[k]) continue
            spotX[m] = scanner.peakX[k]
            spotY[m] = scanner.peakY[k]
            m++
        }
        return m
    }

    /** Distance from a point of the reference frame to the nearest spot of a room light, pixels; [limit] when none is nearer. */
    private fun distanceToRoomLight(x: Double, y: Double, limit: Double): Double {
        var best = limit * limit
        for (k in roomX.indices) {
            val dx = roomX[k] - x
            val dy = roomY[k] - y
            best = min(best, dx * dx + dy * dy)
        }
        return sqrt(best)
    }

    /**
     * The brightest pixel within [reach] of (x, y) in both directions, linear light. With a reach of one, a spot
     * that falls between pixels still counts.
     */
    private fun peak(frame: ByteArray, x: Int, y: Int, reach: Int): Float {
        var top = 0f
        for (yy in max(0, y - reach)..min(height - 1, y + reach)) {
            for (xx in max(0, x - reach)..min(width - 1, x + reach)) top = max(top, lut[frame[yy * width + xx].toInt() and 0xFF])
        }
        return top
    }

    /** The darkest pixel on the square [BUMP_RING] pixels around (x, y), linear light: the level a spot rises from. */
    private fun ringFloor(frame: ByteArray, x: Int, y: Int): Float {
        var floor = Float.MAX_VALUE
        fun ring(xx: Int, yy: Int) {
            if (xx in 0 until width && yy in 0 until height) floor = min(floor, lut[frame[yy * width + xx].toInt() and 0xFF])
        }
        for (d in -BUMP_RING..BUMP_RING) {
            ring(x + d, y - BUMP_RING)
            ring(x + d, y + BUMP_RING)
            ring(x - BUMP_RING, y + d)
            ring(x + BUMP_RING, y + d)
        }
        return if (floor == Float.MAX_VALUE) 0f else floor
    }

    private fun buildMask(scanner: SpotScanner, found: ReferenceSpots) {
        val t = found.threshold
        val n = scanner.countAbove(t)
        maskCount = n
        maskIndex = IntArray(n)
        maskX = ShortArray(n)
        maskY = ShortArray(n)
        maskD = FloatArray(n)
        maskNone = FloatArray(n)
        code = IntArray(n)
        valid = BooleanArray(n) { true }
        current = FloatArray(n)
        boxX0 = width
        boxY0 = height
        boxX1 = 0
        boxY1 = 0
        val cells = if (roomLights) roomCells() else null
        val cellsX = width / ROOM_CELL + 1
        var k = 0
        for (c in 0 until scanner.candidateCount) {
            val i = scanner.candidateAt(c)
            val d = scanner.rawAt(i)
            if (d <= t) continue
            // Lit by a room light, the pixel is lit in every frame and tells nothing; left in, it would only
            // dilute every share of the mask the frames are checked by.
            if (cells != null && isRoomLit(i, d, cells[(i / width / ROOM_CELL) * cellsX + i % width / ROOM_CELL])) continue
            val x = i % width
            val y = i / width
            maskIndex[k] = i
            maskX[k] = x.toShort()
            maskY[k] = y.toShort()
            maskD[k] = d
            maskNone[k] = lut[none[i].toInt() and 0xFF]
            if (x < boxX0) boxX0 = x
            if (x > boxX1) boxX1 = x
            if (y < boxY0) boxY0 = y
            if (y > boxY1) boxY1 = y
            k++
        }
        if (k < n) {
            maskCount = k
            maskIndex = maskIndex.copyOf(k)
            maskX = maskX.copyOf(k)
            maskY = maskY.copyOf(k)
            maskD = maskD.copyOf(k)
            maskNone = maskNone.copyOf(k)
            code = IntArray(k)
            valid = BooleanArray(k) { true }
            current = FloatArray(k)
        }
        // the reference frame as the "previous frame" of the first pattern: everything lit
        previous = maskD.copyOf()
    }

    private fun submitCoded(frame: LumaFrame, pattern: LedPattern): FrameFeedback {
        val data = frame.data
        val scanner = scanner!!
        val registrar = registrar!!
        val closing = pattern.role == FrameRole.ALL

        // the garland can only be near where it was: the box of the lit area, widened by the motion so far
        // and by what the search may add
        val margin = registrar.radius + ceil(registrar.shiftOf(transform)).toInt() + ROI_SLACK
        scanner.scan(
            data, none, enter, threshold,
            max(0, boxX0 - margin), max(0, boxY0 - margin), min(width, boxX1 + 1 + margin), min(height, boxY1 + 1 + margin),
        )
        val found = withoutRoomLights(data, scanner)

        var candidate = transform
        // where the frame is read: nowhere else than the reference with a camera that is declared still
        var reading: Affine? = if (options.assumeStatic) null else candidate
        var residual = 0.0
        var measuredDrift = 0.0
        // spots enough to tell where the garland is, and it is nowhere near where it was
        var lost = false
        if (!options.assumeStatic || closing) {
            // a frame without a single spot is possible (a partial view in which the pattern lights nothing):
            // it is sampled where the previous frame was
            if (found > 0) {
                val r = registrar.register(spotX, spotY, found, transform)
                val enough = if (found < FEW_SPOTS) 0.5 else MIN_INLIER_SHARE
                val ok = r != null && r.inliers >= enough * found && r.residualPx <= MAX_RESIDUAL_PX
                if (options.assumeStatic) {
                    // Only measured: a tripod that was knocked shows here. The closing frame is not decoded, so it
                    // is read where the garland is now: a camera that crept is to show as drift, not as a frame
                    // that looks stale.
                    measuredDrift = if (ok) registrar.medianShift(r!!.transform) else Double.NaN
                    if (ok) reading = r!!.transform
                    lost = !ok && found >= FEW_SPOTS
                } else {
                    if (ok) {
                        candidate = r!!.transform
                        residual = r.residualPx
                    } else if (found >= FEW_SPOTS) {
                        scanner.clear()
                        val shift = registrar.shiftOf(r?.transform ?: transform)
                        return reject(StationProblem.CAMERA_MOVED, found, shift)
                    }
                    // else: a handful of spots that cannot be placed. Not worth the station: the frame is read
                    // where the previous one was, which costs at most the few LEDs it shows (their bit comes
                    // out invalid, never wrong: the complement is registered on its own).
                    measuredDrift = registrar.medianShift(candidate)
                    reading = candidate
                }
            }
        }
        scanner.clear()
        val shift = registrar.shiftOf(candidate)
        sample(data, reading)

        when (pattern.role) {
            FrameRole.BIT_ON -> {
                // a stale frame shows the previous pattern again. This cannot be a hard test: in a partial view
                // the visible LEDs may all keep their state. So it costs a frame or two at most, and a frame
                // that was stale after all is caught by its complement.
                val expected = plan.changeShare(patterns[position - 1], pattern)
                val looksStale = expected >= MIN_EXPECTED_CHANGE && changedShare() < STALE_SHARE * expected
                if (looksStale && staleRetries < MAX_STALE_RETRIES && retriesInRow < options.maxRetries) {
                    staleRetries++
                    retriesInRow++
                    retriedFrames++
                    return FrameFeedback(FrameVerdict.RETRY, found, shift)
                }
                suspectPattern = looksStale
            }

            FrameRole.BIT_OFF -> {
                pairShares()
                val faulty = neitherShare > MAX_NEITHER_SHARE ||
                    (neitherShare >= MIN_FAULT_NEITHER_SHARE && bothShare + neitherShare > MAX_FAULT_SHARE) ||
                    (suspectPattern && bothShare > MAX_BOTH_SHARE)
                if (faulty) {
                    // lit in both frames: one of the two shows the wrong pattern. Dark in both: the frames do
                    // not lie on each other - unless there was hardly anything to see in either.
                    val dark = found + previousSpots < DARK_PAIR_SHARE * spots!!.count
                    val problem = if (bothShare > BOTH_MEANS_TIMING || dark) StationProblem.FRAME_TIMING else StationProblem.CAMERA_MOVED
                    val answer = reject(problem, found, shift)
                    if (answer.verdict == FrameVerdict.RETRY) return answer
                }
                // the shares of a pair that ended the station belong to its diagnosis; those of a frame that
                // was simply taken again do not
                worstBoth = max(worstBoth, bothShare)
                worstNeither = max(worstNeither, neitherShare)
                if (faulty) return FrameFeedback(FrameVerdict.ABORTED, found, shift)
                commitPair(pattern.bit)
            }

            else -> {
                // the closing ALL: a stale frame shows the last complement, about half of the garland. A still
                // camera whose closing frame cannot be put on the reference at all was knocked, not late.
                if (litShare() < MIN_CLOSING_LIT_SHARE) {
                    return reject(if (lost) StationProblem.CAMERA_MOVED else StationProblem.FRAME_TIMING, found, shift)
                }
                drift = measuredDrift
            }
        }

        val swap = previous
        previous = current
        current = swap
        previousSpots = found
        if (!options.assumeStatic) {
            transform = candidate
            maxShift = max(maxShift, shift)
            worstResidual = max(worstResidual, residual)
        }
        accepted()
        return FrameFeedback(FrameVerdict.ACCEPTED, found, shift)
    }

    private fun accepted() {
        position++
        retriesInRow = 0
        staleRetries = 0
    }

    private fun reject(problem: StationProblem, spots: Int, shift: Double): FrameFeedback {
        if (retriesInRow >= options.maxRetries) {
            aborted = problem
            return FrameFeedback(FrameVerdict.ABORTED, spots, shift)
        }
        retriesInRow++
        retriedFrames++
        return FrameFeedback(FrameVerdict.RETRY, spots, shift)
    }

    // ------------------------------------------------------------------------------------- the mask pixels

    /**
     * The frame at the mask pixels, taken where [t] puts them (bilinear), minus the NONE frame; into [current].
     * Null: the camera is taken to be still.
     */
    private fun sample(frame: ByteArray, t: Affine?) {
        val out = current
        val n = maskCount
        if (t == null) {
            for (k in 0 until n) out[k] = lut[frame[maskIndex[k]].toInt() and 0xFF] - maskNone[k]
            return
        }
        val w = width
        val xMax = w - 1
        val yMax = height - 1
        for (k in 0 until n) {
            val x = maskX[k].toDouble()
            val y = maskY[k].toDouble()
            val qx = t.a * x + t.b * y + t.c
            val qy = t.d * x + t.e * y + t.f
            if (!(qx >= 0.0 && qy >= 0.0 && qx <= xMax && qy <= yMax)) {
                // moved out of the picture: reads as dark, which makes the pixel invalid
                out[k] = 0f
                continue
            }
            val x0 = qx.toInt()
            val y0 = qy.toInt()
            val x1 = if (x0 < xMax) x0 + 1 else x0
            val y1 = if (y0 < yMax) y0 + 1 else y0
            val fx = (qx - x0).toFloat()
            val fy = (qy - y0).toFloat()
            val r0 = y0 * w
            val r1 = y1 * w
            val a = lut[frame[r0 + x0].toInt() and 0xFF]
            val b = lut[frame[r0 + x1].toInt() and 0xFF]
            val c = lut[frame[r1 + x0].toInt() and 0xFF]
            val d = lut[frame[r1 + x1].toInt() and 0xFF]
            val top = a + (b - a) * fx
            val bottom = c + (d - c) * fx
            out[k] = top + (bottom - top) * fy - maskNone[k]
        }
    }

    /** Share of the mask whose state, lit or dark, differs between the last accepted frame and this one. */
    private fun changedShare(): Double {
        var changed = 0
        for (k in 0 until maskCount) {
            val d = maskD[k]
            val p = previous[k]
            val c = current[k]
            if ((p >= LIT * d && c < DARK * d) || (p < DARK * d && c >= LIT * d)) changed++
        }
        return changed.toDouble() / maskCount
    }

    /** Shares of the mask lit in both frames of the pair ([previous] is the pattern, [current] its complement), and in neither. */
    private fun pairShares() {
        var both = 0
        var neither = 0
        for (k in 0 until maskCount) {
            val d = maskD[k]
            val p = previous[k]
            val c = current[k]
            if (p >= LIT * d && c >= LIT * d) both++ else if (p < DARK * d && c < DARK * d) neither++
        }
        bothShare = both.toDouble() / maskCount
        neitherShare = neither.toDouble() / maskCount
    }

    private fun litShare(): Double {
        var lit = 0
        for (k in 0 until maskCount) if (current[k] >= LIT * maskD[k]) lit++
        return lit.toDouble() / maskCount
    }

    /**
     * One bit of every mask pixel from the pattern ([previous]) and its complement ([current]). The value,
     * pattern brighter than complement, holds under any tone curve. The bit is valid when the brighter of the
     * two is a fair share of what the pixel shows with everything lit (not two dark samples whose order is
     * noise) and the darker one is clearly darker (not two LEDs of similar strength in one pixel).
     */
    private fun commitPair(bit: Int) {
        val flag = 1 shl bit
        for (k in 0 until maskCount) {
            val p = previous[k]
            val c = current[k]
            val lit = if (p > c) p else c
            val dark = if (p > c) c else p
            if (!(lit >= MIN_LIT * maskD[k] && dark * MIN_CONTRAST <= lit)) valid[k] = false
            if (p > c) code[k] = code[k] or flag
        }
    }

    // ------------------------------------------------------------------------------------------ the result

    private fun decode(): StationDecodeResult {
        val m = maskCount
        val w = width
        val led = IntArray(m)
        var validPixels = 0
        for (k in 0 until m) {
            led[k] = if (valid[k]) plan.ledOfCode(code[k]) else -1
            if (led[k] >= 0) validPixels++
        }

        // connected groups (8 neighbours) of pixels that carry the same LED
        val parent = IntArray(m) { it }
        fun find(a: Int): Int {
            var r = a
            while (parent[r] != r) {
                parent[r] = parent[parent[r]]
                r = parent[r]
            }
            return r
        }

        fun link(k: Int, j: Int) {
            if (led[j] != led[k]) return
            val a = find(k)
            val b = find(j)
            if (a != b) parent[max(a, b)] = min(a, b)
        }
        // The mask is in raster order: the neighbour to the left is the mask pixel before, and the three above
        // are found by a pointer that only moves forward - no table of the size of a frame.
        var above = 0
        for (k in 0 until m) {
            if (led[k] < 0) continue
            val i = maskIndex[k]
            val x = maskX[k].toInt()
            if (x > 0 && k > 0 && maskIndex[k - 1] == i - 1) link(k, k - 1)
            if (maskY[k] > 0) {
                while (above < k && maskIndex[above] < i - w - 1) above++
                var j = above
                while (j < k && maskIndex[j] <= i - w + 1) {
                    val dx = maskIndex[j] - (i - w)
                    // not across the left or the right edge of the image
                    if ((dx > -1 || x > 0) && (dx < 1 || x < w - 1)) link(k, j)
                    j++
                }
            }
        }

        val size = IntArray(m)
        val top = FloatArray(m)
        val topAt = IntArray(m)
        for (k in 0 until m) {
            if (led[k] < 0) continue
            val r = find(k)
            size[r]++
            if (maskD[k] > top[r]) {
                top[r] = maskD[k]
                topAt[r] = k
            }
        }
        // per LED the group with the highest peak, not the largest: a big faint patch (the wall the LED shines
        // on) must not win over its compact direct image
        val best = IntArray(ledCount) { -1 }
        for (k in 0 until m) {
            if (led[k] < 0 || parent[k] != k || size[k] < MIN_GROUP_PIXELS) continue
            val l = led[k]
            if (best[l] < 0 || top[k] > top[best[l]]) best[l] = k
        }

        // the position: centroid of the core, the pixels at or above half of the peak of the group, weighted
        // with what they have above that half. The glow around a LED and a faint second image of it are below
        // the half and do not pull; and a pixel that just reaches it enters with weight zero, so the centroid
        // does not jump with the position of the spot on the pixel grid.
        val sumW = DoubleArray(ledCount)
        val sumX = DoubleArray(ledCount)
        val sumY = DoubleArray(ledCount)
        val area = IntArray(ledCount)
        val clippedPixels = IntArray(ledCount)
        val brightest = FloatArray(ledCount)
        val clip = Srgb.clipLinear - 1e-4f
        for (k in 0 until m) {
            val l = led[k]
            if (l < 0) continue
            val r = find(k)
            if (r != best[l]) continue
            val weight = maskD[k] - CORE_LEVEL * top[r]
            if (weight < 0f) continue
            sumW[l] += weight.toDouble()
            sumX[l] += weight.toDouble() * maskX[k]
            sumY[l] += weight.toDouble() * maskY[k]
            area[l]++
            val shown = maskD[k] + maskNone[k]
            if (shown >= clip) clippedPixels[l]++
            if (shown > brightest[l]) brightest[l] = shown
        }

        val radius = DoubleArray(ledCount)
        val ambiguous = BooleanArray(ledCount)
        for (l in 0 until ledCount) if (best[l] >= 0) radius[l] = sqrt(area[l] / Math.PI)
        for (k in 0 until m) {
            if (led[k] < 0 || parent[k] != k || size[k] < MIN_GROUP_PIXELS) continue
            val l = led[k]
            val main = best[l]
            if (main < 0 || main == k || top[k] < AMBIGUOUS_LEVEL * top[main]) continue
            // a second image of the LED, not a splinter of the first one
            val dx = maskX[topAt[k]] - sumX[l] / sumW[l]
            val dy = maskY[topAt[k]] - sumY[l] / sumW[l]
            val apart = max(MIN_SEPARATION_PX, 3.0 * radius[l])
            if (dx * dx + dy * dy > apart * apart) ambiguous[l] = true
        }

        val observations = ArrayList<LedObservation>()
        val radii = ArrayList<Double>()
        val registrar = registrar!!
        var ambiguousLeds = 0
        for (l in 0 until ledCount) {
            if (best[l] < 0) continue
            val x = sumX[l] / sumW[l]
            val y = sumY[l] / sumW[l]
            val clipped = clippedPixels[l] > 0
            var sigma = if (clipped) max(CLIPPED_SIGMA_PX, 0.5 * radius[l]) else max(COMPACT_SIGMA_PX, 0.25 * radius[l])
            if (area[l] < MIN_GROUP_PIXELS + 2) sigma = max(sigma, FAINT_SIGMA_PX)
            // A LED whose pixels have no spot (no maximum of D) of their own sits on the shoulder of a brighter
            // neighbour, whose pixels cut its core; with no spot anywhere near, what was decoded may be only the
            // light it throws on something beside it.
            // every maximum of D counts here, that of a room light as well: a LED right at the edge of a lamp may
            // have been taken for one
            val offSpot = min(registrar.distanceToSpot(x, y, OFF_SPOT_LIMIT_PX), distanceToRoomLight(x, y, OFF_SPOT_LIMIT_PX))
            if (offSpot > OFF_SPOT_PX) {
                val claim = if (offSpot >= OFF_SPOT_LIMIT_PX) OFF_SPOT_LIMIT_PX else min(offSpot, OFF_SPOT_CAP_PX)
                sigma = max(sigma, OFF_SPOT_SIGMA * claim)
            }
            observations += LedObservation(
                led = l,
                x = x,
                y = y,
                sigmaPx = sigma,
                peak = if (clipped) 1.0 else min(1.0, brightest[l].toDouble()),
                areaPx = area[l],
                ambiguous = ambiguous[l],
            )
            radii += radius[l]
            if (ambiguous[l]) ambiguousLeds++
        }
        radii.sort()

        val found = spots!!
        val problems = ArrayList<StationProblem>()
        if (observations.isEmpty()) {
            problems += StationProblem.NO_LEDS_FOUND
        } else if (observations.size < max(min(options.minLeds, ledCount).toDouble(), options.minDecodedShare * found.count)) {
            problems += StationProblem.TOO_FEW_LEDS
        }
        // with the camera declared still, any motion went into the samples uncorrected
        if (options.assumeStatic && !(drift <= STATIC_DRIFT_PX)) problems += StationProblem.CAMERA_MOVED
        problems += conditions()
        if (ambiguousLeds >= max(MIN_REFLECTED_LEDS.toDouble(), REFLECTED_SHARE * observations.size)) {
            problems += StationProblem.REFLECTIONS
        }

        val diagnostics = diagnostics(problems).copy(
            ledsDecoded = observations.size,
            invalidShare = if (m == 0) 0.0 else 1.0 - validPixels.toDouble() / m,
            medianCoreRadiusPx = if (radii.isEmpty()) 0.0 else radii[radii.size / 2],
            ambiguousLeds = ambiguousLeds,
        )
        return StationDecodeResult(observations, diagnostics)
    }

    /** What the reference frame says about the shooting conditions. */
    private fun conditions(): List<StationProblem> {
        val found = spots ?: return emptyList()
        val problems = ArrayList<StationProblem>()
        val overexposed = found.clippedShare > OVEREXPOSED_CLIPPED_SHARE
        if (backgroundLevel >= BRIGHT_BACKGROUND_LUMA || (found.capped && !overexposed)) problems += StationProblem.BRIGHT_BACKGROUND
        if (overexposed) problems += StationProblem.OVEREXPOSED
        if (found.medianPeak < UNDEREXPOSED_PEAK) problems += StationProblem.UNDEREXPOSED
        val borderMargin = max(MIN_BORDER_MARGIN_PX, BORDER_MARGIN_SHARE * min(width, height))
        if (found.nearBorder(width, height, borderMargin) >= max(1, (BORDER_SPOT_SHARE * found.count).toInt())) {
            problems += StationProblem.OUT_OF_FRAME
        }
        return problems
    }

    /** What is known whether or not the station was decoded. */
    private fun diagnostics(problems: List<StationProblem>): StationDiagnostics {
        val found = spots
        return StationDiagnostics(
            peaksInReference = found?.count ?: 0,
            driftPx = drift,
            maxShiftPx = maxShift,
            registrationResidualPx = worstResidual,
            retriedFrames = retriedFrames,
            worstBothLitShare = worstBoth,
            worstNeitherLitShare = worstNeither,
            clippedPeakShare = found?.clippedShare ?: 0.0,
            medianPeak = found?.medianPeak ?: 0.0,
            backgroundLevel = backgroundLevel,
            problems = problems.sorted(),
        )
    }

    private fun release() {
        none = ByteArray(0)
        scanner = null
        registrar = null
        maskIndex = IntArray(0)
        maskX = ShortArray(0)
        maskY = ShortArray(0)
        maskD = FloatArray(0)
        maskNone = FloatArray(0)
        code = IntArray(0)
        valid = BooleanArray(0)
        previous = FloatArray(0)
        current = FloatArray(0)
        roomX = FloatArray(0)
        roomY = FloatArray(0)
        roomSpotDx = IntArray(0)
        roomSpotDy = IntArray(0)
        testX = IntArray(0)
        testY = IntArray(0)
        darkX = IntArray(0)
        darkY = IntArray(0)
        candidate = IntArray(0)
        needed = FloatArray(0)
        darkFloor = FloatArray(0)
        shown = BooleanArray(0)
        spotX = FloatArray(0)
        spotY = FloatArray(0)
    }

    private companion object {
        /** Fewer spots than this in the reference: there is no garland to decode. */
        const val MIN_SPOTS = 3

        /** A dark frame with spots of its own for this share of the LEDs (and the lit frame likewise) was stale. */
        const val LIT_DARK_FRAME_SHARE = 0.1

        /**
         * A spot is shown by the dark frame as well when the dark frame, shifted by up to [BUMP_REACH] pixels,
         * rises there to this share of what the lit frame rises (a properly dark frame: the noise, a few per
         * cent); when that holds for [STALE_DARK_SPOT_SHARE] of the reference spots under one shift, the dark
         * frame was stale, and for fewer, those are room lights. The rise is measured from the darkest pixel
         * [BUMP_RING] away. The reach covers a hand that moved by a few pixels per frame over the frames that are
         * taken before the station is given up.
         */
        const val DARK_BUMP_SHARE = 0.5f
        const val STALE_DARK_SPOT_SHARE = 0.5
        const val BUMP_REACH = 8
        const val BUMP_RING = 12

        /**
         * NONE shows the edge of a lamp or a window, not a LED, where at least this share of the square
         * [EDGE_RING] pixels around is lit to half the bump: about half of it along a straight edge, a quarter at
         * the outer corner of a window, a few pixels where a LED has a neighbour that close.
         */
        const val EDGE_RING = 4
        const val EDGE_RING_SHARE = 0.25

        /**
         * A pixel of the reference is lit by a room light when NONE, moved as the room-light spot nearest to it
         * within a cell of [ROOM_CELL] pixels is (else as the room lights as a whole), explains this share of D
         * there. Looked for only with at least [MIN_ROOM_SPOTS] such spots: one spot that passed for a room light
         * may be a LED with a light of its size beside it, and its shift then means nothing.
         */
        const val ROOM_PIXEL_SHARE = 0.5f
        const val ROOM_CELL = 16
        const val MIN_ROOM_SPOTS = 3

        /** The shift of the room lights is fitted on squares of 2 * [ROOM_PATCH] + 1 pixels around at most about [MAX_ROOM_PATCHES] of their spots. */
        const val ROOM_PATCH = 2
        const val MAX_ROOM_PATCHES = 64

        /**
         * A spot is a room light when the dark frame, moved by that shift, differs from the lit one around it by
         * less than this share of the light there: the noise, and a quarter of a pixel of the fit on the edge of a
         * lamp, against about a half for a LED with a light of half its strength beside it.
         */
        const val ROOM_MISMATCH = 0.2f

        /** A sample counts as lit from this share of D up, as dark below [DARK]. */
        const val LIT = 0.5f
        const val DARK = 0.25f

        /** A bit is valid when the brighter sample of its pair reaches this share of D ... */
        const val MIN_LIT = 0.4f

        /** ... and is at least this many times the darker one. */
        const val MIN_CONTRAST = 3f

        /** A frame is registered when this share of its spots falls on reference spots ... */
        const val MIN_INLIER_SHARE = 0.6

        /** ... within this median distance, pixels. */
        const val MAX_RESIDUAL_PX = 1.0

        /** With fewer spots than this in a frame half of them is enough: one stray spot must not reject it. */
        const val FEW_SPOTS = 6

        /** Extra pixels around the search window of a frame. */
        const val ROI_SLACK = 16

        /**
         * A complement is rejected when more than [MAX_NEITHER_SHARE] of the mask is dark in both frames of the
         * pair, or when the shares lit in both and dark in both together exceed [MAX_FAULT_SHARE] with at
         * least [MIN_FAULT_NEITHER_SHARE] dark in both. A stale complement gives both + neither = 1; a complement
         * whose pattern was stale gives about 0.25 + 0.25. Clean pairs measured 0 / 0 on the simulated garland,
         * a dense garland at ten times the saturation level 0.09 / 0.
         *
         * Lit in both alone is no fault: it is what every pixel of a light that is not the garland shows (a
         * lamp, another chain of lights, a reflection of the room) once the hand has moved it against the dark
         * frame, and what the glow that many LEDs throw on a wall shows. Only after a pattern that looked stale
         * and was taken all the same does more than [MAX_BOTH_SHARE] lit in both reject the pair.
         */
        const val MAX_BOTH_SHARE = 0.2
        const val MAX_NEITHER_SHARE = 0.3
        const val MAX_FAULT_SHARE = 0.35
        const val MIN_FAULT_NEITHER_SHARE = 0.1

        /** A rejected pair with more than this share lit in both frames is a timing fault, not a moved camera. */
        const val BOTH_MEANS_TIMING = 0.12

        /** Both frames of a rejected pair together show fewer spots than this share of the reference: the LEDs were off. */
        const val DARK_PAIR_SHARE = 0.3

        /** The stale test of a pattern is skipped when the plan changes fewer LEDs than this share from the frame before. */
        const val MIN_EXPECTED_CHANGE = 0.2

        /** A pattern is suspected stale when the mask changed less than this share of what the plan changes. */
        const val STALE_SHARE = 0.15
        const val MAX_STALE_RETRIES = 2

        /** The closing ALL must light at least this share of the mask (clean: above 0.9; stale: about 0.5). */
        const val MIN_CLOSING_LIT_SHARE = 0.7

        const val MIN_GROUP_PIXELS = 3

        /** The core of a spot: the pixels from this share of its peak up. */
        const val CORE_LEVEL = 0.5f

        /** A second group of a LED from this share of the peak of the main one makes the LED ambiguous ... */
        const val AMBIGUOUS_LEVEL = 0.3f

        /** ... when its peak is farther from the main one than this (and than three core radii), pixels. */
        const val MIN_SEPARATION_PX = 4.0

        /** Expected error of a compact unsaturated spot, of a clipped one and of one with hardly any pixels. */
        const val COMPACT_SIGMA_PX = 0.3
        const val CLIPPED_SIGMA_PX = 1.0
        const val FAINT_SIGMA_PX = 0.5

        /**
         * A position farther than [OFF_SPOT_PX] from every spot of the reference frame gets an expected error of
         * [OFF_SPOT_SIGMA] times that distance, counted up to [OFF_SPOT_CAP_PX]; one with no spot within
         * [OFF_SPOT_LIMIT_PX] gets [OFF_SPOT_SIGMA] times that limit. On the simulated garlands (200 and 600 LEDs,
         * plain and with uneven LEDs and glow, at the settled level and five times above it), no position within
         * 1 px of a spot was off by more than 0.7 px; those 1 to 3 px from the nearest spot were off by up to
         * 2.4 px (median 0.4 to 1.1), those 3 to 8 px away by up to 2.4 px as well (median 0.1 to 0.5): beyond
         * a few pixels the distance says nothing more. Patches of glow decoded far from every spot were off by
         * about 20 px in earlier versions of the decoder.
         */
        const val OFF_SPOT_PX = 1.0
        const val OFF_SPOT_SIGMA = 0.5
        const val OFF_SPOT_CAP_PX = 3.0
        const val OFF_SPOT_LIMIT_PX = 12.0

        /** Median luma of the NONE frame from which the room counts as bright (about 5 % of the full scale). */
        const val BRIGHT_BACKGROUND_LUMA = 64.0

        /** The aiming loop tolerates 10 % of clipped spots; a station is called overexposed well above that. */
        const val OVEREXPOSED_CLIPPED_SHARE = 0.25

        /** Median spot below this share of the full scale: the LEDs are faint (the aiming loop targets 0.25..0.7). */
        const val UNDEREXPOSED_PEAK = 0.10

        /** Spots closer to the border than this share of the smaller image side (at least so many pixels) touch it. */
        const val BORDER_MARGIN_SHARE = 0.02f
        const val MIN_BORDER_MARGIN_PX = 6f

        /** That many of the spots (at least one) at the border: a part of the garland is outside. */
        const val BORDER_SPOT_SHARE = 0.01

        /** That many ambiguous LEDs, and that share of the decoded ones, are reported as reflections. */
        const val MIN_REFLECTED_LEDS = 3
        const val REFLECTED_SHARE = 0.05

        /** With assumeStatic, a closing frame displaced by more than this means the camera was not still. */
        const val STATIC_DRIFT_PX = 1.5
    }
}
