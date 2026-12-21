package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.math.CameraIntrinsics
import io.github.vasilpahomov.lianamapper.base.math.Mat3
import io.github.vasilpahomov.lianamapper.base.math.Pose
import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Advice
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.AxisFit
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.GUIDANCE_SECTORS
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LMAP_HEADER_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LMAP_RECORD_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.LedMapEntry
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.ReconWarning
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.base.model.StationCapture
import io.github.vasilpahomov.lianamapper.base.model.StationDiagnostics
import io.github.vasilpahomov.lianamapper.base.model.StationMeta
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapCodecTest {
    private val codec = DefaultMapCodec()

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    // ------------------------------------------------------------------------------------------ ledmap.bin

    /** Three LEDs, every byte written out by hand from the table of docs/mapping.md, section 3. */
    private val tinyMap = LedMap(
        entries = listOf(
            LedMapEntry(Vec3(1.0, -1.0, 0.25), LedStatus.MULTI_VIEW, 5),
            LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0),
            LedMapEntry(Vec3(-0.25, 0.0, -1.0), LedStatus.INTERPOLATED, 0),
        ),
        zIsUp = true,
        zIsAxis = true,
    )

    private val tinyBytes = bytes(
        0x4C, 0x4D, 0x41, 0x50,             // "LMAP"
        0x01,                               // version
        0x03,                               // flags: +Z up, Z is the fitted axis
        0x03, 0x00,                         // count
        0x08, 0x00,                         // record size
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // reserved
        // LED 0: x = 32767, y = -32767, z = round(0.25 * 32767) = 8192, quality 4, 5 views
        0xFF, 0x7F, 0x01, 0x80, 0x00, 0x20, 0x04, 0x05,
        // LED 1: no position
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        // LED 2: x = round(-0.25 * 32767) = -8192, y = 0, z = -32767, quality 1, no views
        0x00, 0xE0, 0x00, 0x00, 0x01, 0x80, 0x01, 0x00,
    )

    @Test
    fun `a tiny map encodes to the bytes of the specification`() {
        assertContentEquals(tinyBytes, codec.encodeLmap(tinyMap))
        assertEquals(LMAP_HEADER_SIZE + 3 * LMAP_RECORD_SIZE, tinyBytes.size)
    }

    @Test
    fun `the bytes of the specification decode to the tiny map`() {
        val map = codec.decodeLmap(tinyBytes)
        assertTrue(map.zIsUp)
        assertTrue(map.zIsAxis)
        assertEquals(3, map.entries.size)
        assertEquals(LedStatus.MULTI_VIEW, map.entries[0].status)
        assertEquals(5, map.entries[0].views)
        assertEquals(Vec3(1.0, -1.0, 8192 / 32767.0), map.entries[0].position)
        assertEquals(LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0), map.entries[1])
        assertEquals(LedStatus.INTERPOLATED, map.entries[2].status)
        assertEquals(Vec3(-8192 / 32767.0, 0.0, -1.0), map.entries[2].position)
    }

    @Test
    fun `flags are two independent bits`() {
        for (up in listOf(false, true)) for (axis in listOf(false, true)) {
            val encoded = codec.encodeLmap(tinyMap.copy(zIsUp = up, zIsAxis = axis))
            assertEquals((if (up) 1 else 0) or (if (axis) 2 else 0), encoded[5].toInt())
            val decoded = codec.decodeLmap(encoded)
            assertEquals(up, decoded.zIsUp)
            assertEquals(axis, decoded.zIsAxis)
        }
        // bits this version does not know, and the reserved bytes, are not its business
        val future = tinyBytes.copyOf()
        future[5] = 0xF3.toByte()
        future[12] = 0x7F
        assertEquals(codec.decodeLmap(tinyBytes), codec.decodeLmap(future))
    }

    @Test
    fun `a map survives the round trip within half a step of the grid`() {
        val random = SplitMix(7)
        val entries = List(1024) { i ->
            when (i % 5) {
                0 -> LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0)
                else -> LedMapEntry(
                    Vec3(2 * random.nextDouble() - 1, 2 * random.nextDouble() - 1, 2 * random.nextDouble() - 1),
                    LedStatus.ofCode(i % 5),
                    i % 256,
                )
            }
        }
        val map = LedMap(entries, zIsUp = true, zIsAxis = false)
        val encoded = codec.encodeLmap(map)
        assertEquals(LMAP_HEADER_SIZE + LMAP_RECORD_SIZE * 1024, encoded.size)
        val decoded = codec.decodeLmap(encoded)
        assertEquals(1024, decoded.entries.size)
        for (i in entries.indices) {
            val a = entries[i]
            val b = decoded.entries[i]
            assertEquals(a.status, b.status, "LED $i")
            assertEquals(a.views, b.views, "LED $i")
            assertTrue(a.position.distanceTo(b.position) <= 0.87 / 32767, "LED $i: ${a.position} -> ${b.position}")
        }
        // what was read is on the grid: writing it again changes nothing
        assertContentEquals(encoded, codec.encodeLmap(decoded))
    }

    @Test
    fun `values that do not fit are stored at the limit and a LED without a position gets zeros`() {
        val map = LedMap(
            listOf(
                LedMapEntry(Vec3(1.5, -7.0, 1.00001), LedStatus.TWO_VIEWS, 300),
                // whatever an unknown LED carries is not written
                LedMapEntry(Vec3(0.3, Double.NaN, 0.1), LedStatus.UNKNOWN, 9),
                LedMapEntry(Vec3(0.0, 0.0, 0.0), LedStatus.SINGLE_VIEW, -4),
            ),
        )
        val encoded = codec.encodeLmap(map)
        assertContentEquals(bytes(0xFF, 0x7F, 0x01, 0x80, 0xFF, 0x7F, 0x03, 0xFF), encoded.copyOfRange(16, 24))
        assertContentEquals(ByteArray(8), encoded.copyOfRange(24, 32))
        assertContentEquals(bytes(0, 0, 0, 0, 0, 0, 0x02, 0x00), encoded.copyOfRange(32, 40))
        assertEquals(1, encoded[5].toInt(), "the defaults of LedMap: +Z up, no fitted axis")
    }

    @Test
    fun `a map that cannot be written is refused`() {
        assertFailsWith<IllegalArgumentException> { codec.encodeLmap(LedMap(emptyList())) }
        assertFailsWith<IllegalArgumentException> {
            codec.encodeLmap(LedMap(List(65536) { LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0) }))
        }
        val e = assertFailsWith<IllegalArgumentException> {
            codec.encodeLmap(LedMap(listOf(LedMapEntry(Vec3(0.0, Double.NaN, 0.0), LedStatus.MULTI_VIEW, 3))))
        }
        assertTrue("LED 0" in e.message!!, e.message)
        // the largest count a u16 holds is fine
        val largest = codec.encodeLmap(LedMap(List(65535) { LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0) }))
        assertEquals(65535, codec.decodeLmap(largest).entries.size)
    }

    @Test
    fun `malformed map files are refused with a message that names the fault`() {
        fun refused(bytes: ByteArray, vararg words: String) {
            val e = assertFailsWith<IllegalArgumentException> { codec.decodeLmap(bytes) }
            val message = assertNotNull(e.message)
            for (word in words) assertTrue(word in message, "\"$message\" does not mention \"$word\"")
        }

        refused(ByteArray(0), "0 bytes")
        refused(tinyBytes.copyOf(15), "15 bytes")
        // the magic, byte by byte
        for (i in 0 until 4) refused(tinyBytes.copyOf().also { it[i] = 'x'.code.toByte() }, "LMAP")
        refused("lmap".toByteArray() + tinyBytes.copyOfRange(4, tinyBytes.size), "LMAP")
        // the version
        refused(tinyBytes.copyOf().also { it[4] = 0 }, "version 0")
        refused(tinyBytes.copyOf().also { it[4] = 2 }, "version 2")
        // the record size
        refused(tinyBytes.copyOf().also { it[8] = 12 }, "record size 12")
        refused(tinyBytes.copyOf().also { it[9] = 1 }, "record size 264")
        // the count against the length: one byte short, one byte long, a record short, a record long
        refused(tinyBytes.copyOf(tinyBytes.size - 1), "3 LEDs", "40 bytes", "39")
        refused(tinyBytes + 0, "3 LEDs", "40 bytes", "41")
        refused(tinyBytes.copyOf(tinyBytes.size - 8), "40 bytes", "32")
        refused(tinyBytes + ByteArray(8), "40 bytes", "48")
        refused(tinyBytes.copyOf().also { it[6] = 4 }, "4 LEDs", "48 bytes")
        refused(tinyBytes.copyOf().also { it[7] = 1 }, "259 LEDs")
        // a header alone
        refused(tinyBytes.copyOf(16).also { it[6] = 0 }, "without LEDs")
        refused(tinyBytes.copyOf(16), "3 LEDs")
        // a quality the format does not define
        refused(tinyBytes.copyOf().also { it[16 + 8 + 6] = 5 }, "LED 1", "quality 5")
        refused(tinyBytes.copyOf().also { it[16 + 16 + 6] = 0xFF.toByte() }, "LED 2", "quality 255")
    }

    @Test
    fun `i16 limits decode symmetrically`() {
        val raw = tinyBytes.copyOf()
        // x = -32768 does not occur in files written here, but it is a valid i16
        raw[16] = 0x00
        raw[17] = 0x80.toByte()
        val x = codec.decodeLmap(raw).entries[0].position.x
        assertEquals(-32768 / 32767.0, x)
        // and it goes back to the limit of the canonical range
        assertContentEquals(bytes(0x01, 0x80), codec.encodeLmap(codec.decodeLmap(raw)).copyOfRange(16, 18))
    }

    // -------------------------------------------------------------------------------------- reconstruction

    private fun reconstruction(): Reconstruction {
        val leds = listOf(
            LedPoint(0, Vec3(0.5, -0.25, 1.0), LedStatus.MULTI_VIEW, seenBy = 4, usedViews = 3, reprojErrorPx = 0.4, sigma = 0.004),
            LedPoint(1, Vec3(-1.0, 0.125, -0.75), LedStatus.TWO_VIEWS, seenBy = 2, usedViews = 2, reprojErrorPx = 0.9, sigma = 0.02),
            LedPoint(2, Vec3(0.1, 0.2, 0.3), LedStatus.SINGLE_VIEW, seenBy = 1, usedViews = 1),
            LedPoint(3, Vec3(0.0, 0.0, -0.5), LedStatus.INTERPOLATED),
            LedPoint(4, null, LedStatus.UNKNOWN, seenBy = 1),
        )
        val coverage = DoubleArray(GUIDANCE_SECTORS) { if (it % 3 == 0) Double.NaN else it / 40.0 }
        return Reconstruction(
            ledCount = 5,
            leds = leds,
            stations = listOf(
                StationPose(
                    stationId = 1, registered = true,
                    pose = Pose(Mat3.rodrigues(Vec3(0.3, -1.1, 0.2)), Vec3(0.01, -0.2, 3.5)),
                    azimuthDeg = -90.0, observations = 120, sharedLeds = 80, inliers = 117, rmsPx = 0.42,
                ),
                StationPose(stationId = 2, registered = false, observations = 7),
                StationPose(
                    stationId = 5, registered = true,
                    pose = Pose(Mat3.rotZ(1.0) * Mat3.rotX(-0.4), Vec3(1.0, 2.0, 3.0)),
                    azimuthDeg = 179.5, observations = 99, sharedLeds = 60, inliers = 90, rmsPx = Double.NaN,
                ),
            ),
            axis = AxisFit(c0 = 0.4, c1 = -0.3, c2 = 0.01, relativeResidual = 0.07, winding = -1),
            stats = ReconStats(
                ledCount = 5, seen = 4, multiView = 1, twoViews = 1, singleView = 1, interpolated = 1, unknown = 1,
                stationsTotal = 3, stationsRegistered = 2, observationsTotal = 226, rejectedObservations = 9,
                rmsReprojPx = 0.61, medianRelError = 0.004, p90RelError = Double.POSITIVE_INFINITY, modelHeight = 2.0,
                focalPx = 1011.5, focalInitialPx = 1000.0, gravitySpreadDeg = 1.7,
                warnings = listOf(ReconWarning.WEAK_STATION, ReconWarning.MANY_REJECTED),
            ),
            guidance = Guidance(
                advice = listOf(
                    Advice(AdviceKind.MOVE_AROUND, degrees = -35.0),
                    Advice(AdviceKind.STATION_NOT_REGISTERED, stationId = 2),
                    Advice(AdviceKind.IMPROVE_ACCURACY, degrees = 120.0, stationId = 7),
                ),
                complete = true,
                sectorCoverage = coverage,
                recommendedAzimuthDeg = 47.25,
                maxStepDeg = 35.0,
            ),
        )
    }

    @Test
    fun `a reconstruction becomes a map of ledCount entries`() {
        val map = codec.toLedMap(reconstruction())
        assertTrue(map.zIsUp)
        assertTrue(map.zIsAxis, "the reconstruction has a fitted axis")
        assertEquals(
            listOf(
                LedMapEntry(Vec3(0.5, -0.25, 1.0), LedStatus.MULTI_VIEW, 3),
                LedMapEntry(Vec3(-1.0, 0.125, -0.75), LedStatus.TWO_VIEWS, 2),
                LedMapEntry(Vec3(0.1, 0.2, 0.3), LedStatus.SINGLE_VIEW, 1),
                LedMapEntry(Vec3(0.0, 0.0, -0.5), LedStatus.INTERPOLATED, 0),
                LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0),
            ),
            map.entries,
        )
        assertFalse(codec.toLedMap(reconstruction().copy(axis = null)).zIsAxis)

        // the quality byte of the file is the code of the status
        val encoded = codec.encodeLmap(map)
        assertEquals(listOf(4, 3, 2, 1, 0), List(5) { encoded[16 + 8 * it + 6].toInt() })
        assertEquals(listOf(3, 2, 1, 0, 0), List(5) { encoded[16 + 8 * it + 7].toInt() })
    }

    @Test
    fun `a reconstruction with odd entries still gives one record per LED`() {
        val r = reconstruction()
        val odd = r.copy(
            ledCount = 6,
            leds = listOf(
                // out of order, one missing (LED 5), one without a usable position, one with too many views
                r.leds[2],
                r.leds[0].copy(usedViews = 1000),
                LedPoint(1, Vec3(Double.NaN, 0.0, 0.0), LedStatus.MULTI_VIEW, usedViews = 3),
                LedPoint(3, null, LedStatus.TWO_VIEWS, usedViews = 2),
                r.leds[4],
            ),
        )
        val map = codec.toLedMap(odd)
        assertEquals(6, map.entries.size)
        assertEquals(LedMapEntry(Vec3(0.5, -0.25, 1.0), LedStatus.MULTI_VIEW, 255), map.entries[0])
        assertEquals(LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0), map.entries[1])
        assertEquals(LedMapEntry(Vec3(0.1, 0.2, 0.3), LedStatus.SINGLE_VIEW, 1), map.entries[2])
        for (i in 3..5) assertEquals(LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0), map.entries[i], "LED $i")
        // and the file can be written
        assertEquals(16 + 6 * 8, codec.encodeLmap(map).size)
    }

    @Test
    fun `the empty reconstruction of the contract becomes a map without positions`() {
        val empty = Reconstruction.empty(4, emptyList(), Guidance(listOf(Advice(AdviceKind.SHOOT_FIRST_STATION)), complete = false))
        val map = codec.toLedMap(empty)
        assertEquals(List(4) { LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0) }, map.entries)
        assertFalse(map.zIsAxis)
        assertContentEquals(ByteArray(32), codec.encodeLmap(map).copyOfRange(16, 48))
    }

    // ------------------------------------------------------------------------------------------------- CSV

    @Test
    fun `the CSV has a header and one line per LED`() {
        val csv = codec.toCsv(reconstruction())
        assertEquals(
            """
            index,x,y,z,status,views,sigma
            0,0.500000,-0.250000,1.000000,MULTI_VIEW,3,0.004000
            1,-1.000000,0.125000,-0.750000,TWO_VIEWS,2,0.020000
            2,0.100000,0.200000,0.300000,SINGLE_VIEW,1,
            3,0.000000,0.000000,-0.500000,INTERPOLATED,0,
            4,,,,UNKNOWN,0,

            """.trimIndent(),
            csv,
        )
        for (line in csv.trimEnd().lines()) assertEquals(7, line.split(',').size, line)
    }

    @Test
    fun `the CSV does not depend on the locale`() {
        val before = java.util.Locale.getDefault()
        try {
            // a locale with a decimal comma
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ru-RU"))
            assertTrue("0,0.500000,-0.250000,1.000000,MULTI_VIEW,3,0.004000" in codec.toCsv(reconstruction()))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    // ------------------------------------------------------------------------------------------------ JSON

    private fun session(): MappingSession {
        val full = StationCapture(
            id = 1,
            observations = listOf(
                LedObservation(led = 3, x = 101.25, y = 77.5, sigmaPx = 0.35, peak = 0.41, areaPx = 9, ambiguous = false),
                LedObservation(led = 199, x = 0.0, y = 959.0, sigmaPx = 2.5, peak = 1.0, areaPx = 31, ambiguous = true),
                LedObservation(led = 4, x = Double.NaN, y = Double.NEGATIVE_INFINITY, sigmaPx = Double.NaN),
            ),
            upInCamera = Vec3(0.02, -0.999, 0.03),
            diagnostics = StationDiagnostics(
                peaksInReference = 140, ledsDecoded = 131, ledsNeeded = 28, driftPx = 3.5, maxShiftPx = 9.25, registrationResidualPx = 0.31,
                retriedFrames = 2, invalidShare = 0.12, worstBothLitShare = 0.03, worstNeitherLitShare = 0.04,
                clippedPeakShare = 0.07, medianPeak = 0.44, backgroundLevel = 12.0, medianCoreRadiusPx = 1.6,
                ambiguousLeds = 1, problems = listOf(StationProblem.OVEREXPOSED, StationProblem.REFLECTIONS),
            ),
            meta = StationMeta(
                level = 6, exposureNs = 10_000_000L, iso = 50, manualExposure = true, focalLengthMm = 4.38,
                physicalCameraId = "2", gravitySpreadDeg = 0.4, headingDeg = -37.5, durationMs = 4_321L, framesTaken = 21,
                method = CaptureMethod.TURN_OBJECT,
            ),
        )
        // everything unknown: nulls and NaN
        val bare = StationCapture(id = 2, observations = emptyList(), upInCamera = null)
        val odd = StationCapture(
            id = 7,
            observations = listOf(LedObservation(0, 1.0, 2.0)),
            upInCamera = Vec3(Double.NaN, 0.0, 1.0),
            diagnostics = StationDiagnostics(driftPx = Double.NaN, problems = StationProblem.entries),
            meta = StationMeta(exposureNs = Long.MAX_VALUE, durationMs = Long.MIN_VALUE + 1),
        )
        return MappingSession(
            name = "Ёлка \"2026\"\n\\ second line",
            createdAtMs = 1_795_000_000_123L,
            deviceName = "liana-a1b2c3",
            ledCount = 200,
            intrinsics = CameraIntrinsics(1600, 1200, 1250.5, 1249.25, 799.5, 599.5),
            stations = listOf(full, bare, odd),
            reconstruction = reconstruction(),
        )
    }

    /** Data classes compare arrays by identity, so Guidance needs help. */
    private fun assertSameSession(expected: MappingSession, actual: MappingSession) {
        assertEquals(expected.copy(reconstruction = null), actual.copy(reconstruction = null))
        val a = expected.reconstruction
        val b = actual.reconstruction
        if (a == null || b == null) {
            assertEquals(a, b)
            return
        }
        assertContentEquals(a.guidance.sectorCoverage, b.guidance.sectorCoverage)
        val blank = DoubleArray(0)
        assertEquals(a.guidance.copy(sectorCoverage = blank), b.guidance.copy(sectorCoverage = blank))
        val guidance = Guidance(emptyList(), false, blank)
        assertEquals(a.copy(guidance = guidance), b.copy(guidance = guidance))
    }

    /** What a round trip makes of a session: numbers that are not finite come back as NaN. */
    private fun MappingSession.asRead(): MappingSession = copy(
        stations = stations.map { s ->
            s.copy(observations = s.observations.map { o -> o.copy(x = o.x.orNaN(), y = o.y.orNaN()) })
        },
        reconstruction = reconstruction?.let { r -> r.copy(stats = r.stats.copy(p90RelError = r.stats.p90RelError.orNaN())) },
    )

    private fun Double.orNaN(): Double = if (isFinite()) this else Double.NaN

    @Test
    fun `a full session survives the round trip, NaN and nulls included`() {
        val session = session()
        val json = codec.sessionToJson(session)
        val back = codec.sessionFromJson(json)
        assertSameSession(session.asRead(), back)
        // spot checks of what must not get lost on the way
        assertNull(back.stations[1].upInCamera)
        assertTrue(back.stations[1].meta.focalLengthMm.isNaN() && back.stations[1].meta.headingDeg.isNaN())
        assertTrue(back.stations[0].observations[2].x.isNaN() && back.stations[0].observations[2].y.isNaN())
        assertTrue(back.stations[2].upInCamera!!.x.isNaN())
        assertEquals(1.0, back.stations[2].upInCamera!!.z)
        assertEquals(Long.MAX_VALUE, back.stations[2].meta.exposureNs)
        assertEquals(CaptureMethod.TURN_OBJECT, back.stations[0].meta.method)
        assertEquals(CaptureMethod.WALK_AROUND, back.stations[1].meta.method)
        assertEquals(session.name, back.name)
        val r = assertNotNull(back.reconstruction)
        assertNull(r.leds[4].position)
        assertTrue(r.leds[2].sigma.isNaN() && r.leds[3].reprojErrorPx.isNaN())
        assertNull(r.stations[1].pose)
        assertNull(r.stations[1].azimuthDeg)
        assertEquals(session.reconstruction!!.stations[0].pose, r.stations[0].pose)
        assertTrue(r.stations[2].rmsPx.isNaN())
        assertTrue(r.guidance.sectorCoverage[0].isNaN())
        assertEquals(1.0 / 40.0, r.guidance.sectorCoverage[1])
        assertTrue(r.guidance.advice[1].degrees.isNaN())
        // writing what was read gives the same text: nothing drifts from save to save
        assertEquals(codec.sessionToJson(back), codec.sessionToJson(codec.sessionFromJson(codec.sessionToJson(back))))
    }

    @Test
    fun `a session without stations and without a reconstruction survives too`() {
        val session = MappingSession("", 0L, "demo", 1, CameraIntrinsics.centered(640, 480, 500.0), emptyList(), null)
        val back = codec.sessionFromJson(codec.sessionToJson(session))
        assertEquals(session, back)

        val noAxis = session().copy(reconstruction = reconstruction().copy(axis = null, guidance = Guidance(listOf(Advice(AdviceKind.COMPLETE)), true)))
        val read = codec.sessionFromJson(codec.sessionToJson(noAxis))
        assertNull(read.reconstruction!!.axis)
        assertNull(read.reconstruction!!.guidance.recommendedAzimuthDeg)
        assertEquals(GUIDANCE_SECTORS, read.reconstruction!!.guidance.sectorCoverage.size)
        assertTrue(read.reconstruction!!.guidance.sectorCoverage.all { it.isNaN() })
    }

    @Test
    fun `the JSON is valid, starts with format and version and writes non-finite numbers as null`() {
        val json = codec.sessionToJson(session())
        assertFalse("NaN" in json || "Infinity" in json, "a JSON parser of another language would choke")
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals(listOf("format", "version"), root.keys.take(2))
        assertEquals(DefaultMapCodec.SESSION_FORMAT, root["format"]!!.jsonPrimitive.content)
        assertEquals("1", root["version"]!!.jsonPrimitive.content)
        assertEquals(
            setOf("format", "version", "name", "createdAtMs", "deviceName", "ledCount", "intrinsics", "stations", "reconstruction"),
            root.keys,
        )
        val stations = root["stations"]!!.jsonArray
        val observation = stations[0].jsonObject["observations"]!!.jsonArray[2].jsonObject
        assertEquals(JsonNull, observation["x"])
        assertEquals(JsonNull, observation["y"])
        assertEquals(JsonNull, observation["sigmaPx"])
        assertEquals(JsonNull, stations[1].jsonObject["upInCamera"])
        assertEquals(JsonNull, stations[1].jsonObject["meta"]!!.jsonObject["focalLengthMm"])
        assertEquals(JsonArray(listOf(JsonNull, JsonPrimitive(0.0), JsonPrimitive(1.0))), stations[2].jsonObject["upInCamera"])
        val reconstruction = root["reconstruction"]!!.jsonObject
        assertEquals(JsonNull, reconstruction["stats"]!!.jsonObject["p90RelError"])
        assertEquals(JsonNull, reconstruction["leds"]!!.jsonArray[4].jsonObject["position"])
        assertEquals(JsonNull, reconstruction["stations"]!!.jsonArray[1].jsonObject["pose"])
        assertEquals(9, reconstruction["stations"]!!.jsonArray[0].jsonObject["pose"]!!.jsonObject["r"]!!.jsonArray.size)
        assertEquals("MULTI_VIEW", reconstruction["leds"]!!.jsonArray[0].jsonObject["status"]!!.jsonPrimitive.content)
        // every field of the model is there under its Kotlin name
        assertEquals(
            setOf("led", "x", "y", "sigmaPx", "peak", "areaPx", "ambiguous"),
            observation.keys,
        )
        assertEquals(
            setOf(
                "peaksInReference", "ledsDecoded", "ledsNeeded", "driftPx", "maxShiftPx", "registrationResidualPx", "retriedFrames",
                "invalidShare", "worstBothLitShare", "worstNeitherLitShare", "clippedPeakShare", "medianPeak",
                "backgroundLevel", "medianCoreRadiusPx", "ambiguousLeds", "problems",
            ),
            stations[0].jsonObject["diagnostics"]!!.jsonObject.keys,
        )
        assertEquals(
            setOf(
                "level", "exposureNs", "iso", "manualExposure", "focalLengthMm", "physicalCameraId", "gravitySpreadDeg",
                "headingDeg", "durationMs", "framesTaken", "method",
            ),
            stations[0].jsonObject["meta"]!!.jsonObject.keys,
        )
        assertEquals(
            setOf(
                "ledCount", "seen", "multiView", "twoViews", "singleView", "interpolated", "unknown", "stationsTotal",
                "stationsRegistered", "observationsTotal", "rejectedObservations", "rmsReprojPx", "medianRelError",
                "p90RelError", "modelHeight", "focalPx", "focalInitialPx", "gravitySpreadDeg", "warnings",
            ),
            reconstruction["stats"]!!.jsonObject.keys,
        )
    }

    /** The session JSON with one thing changed: [path] leads to an object, [edit] rewrites it. */
    private fun edited(vararg path: Any, edit: (MutableMap<String, JsonElement>) -> Unit): String {
        fun walk(element: JsonElement, depth: Int): JsonElement {
            if (depth == path.size) return JsonObject(element.jsonObject.toMutableMap().also(edit))
            return when (val step = path[depth]) {
                is String -> JsonObject(element.jsonObject.toMutableMap().also { it[step] = walk(it.getValue(step), depth + 1) })
                else -> JsonArray(element.jsonArray.toMutableList().also { it[step as Int] = walk(it[step], depth + 1) })
            }
        }
        return walk(Json.parseToJsonElement(codec.sessionToJson(session())), 0).toString()
    }

    @Test
    fun `fields a reader does not know are ignored`() {
        val json = edited { it["futureField"] = JsonPrimitive(42); it["another"] = JsonArray(listOf(JsonNull)) }
            .let { text ->
                // and inside the nested objects as well
                val root = Json.parseToJsonElement(text).jsonObject.toMutableMap()
                root["intrinsics"] = JsonObject(root.getValue("intrinsics").jsonObject + ("k1" to JsonPrimitive(-0.1)))
                JsonObject(root).toString()
            }
        assertSameSession(session().asRead(), codec.sessionFromJson(json))

        val deep = edited("stations", 0, "observations", 0) { it["colour"] = JsonPrimitive("white") }
        assertSameSession(session().asRead(), codec.sessionFromJson(deep))
        val deeper = edited("reconstruction", "guidance") { it["hint"] = JsonObject(mapOf("a" to JsonPrimitive(true))) }
        assertSameSession(session().asRead(), codec.sessionFromJson(deeper))

        // names of a newer writer in the enum lists are skipped, the known ones stay
        val newer = edited("stations", 0, "diagnostics") {
            it["problems"] = JsonArray(listOf(JsonPrimitive("MOON_TOO_BRIGHT"), JsonPrimitive("OVEREXPOSED")))
        }
        assertEquals(listOf(StationProblem.OVEREXPOSED), codec.sessionFromJson(newer).stations[0].diagnostics.problems)
    }

    @Test
    fun `fields that are missing take their defaults`() {
        val json = edited("stations", 0) { it.remove("diagnostics"); it.remove("meta") }
        val station = codec.sessionFromJson(json).stations[0]
        assertEquals(StationDiagnostics(), station.diagnostics)
        assertEquals(StationMeta(), station.meta)
        assertEquals(3, station.observations.size)

        val observation = edited("stations", 0, "observations", 0) {
            it.remove("sigmaPx"); it.remove("peak"); it.remove("areaPx"); it.remove("ambiguous")
        }
        assertEquals(LedObservation(3, 101.25, 77.5), codec.sessionFromJson(observation).stations[0].observations[0])

        val noStats = edited("reconstruction") { it.remove("stats") }
        assertEquals(ReconStats(), codec.sessionFromJson(noStats).reconstruction!!.stats)
    }

    @Test
    fun `the capture method is kept, and a session of an older or newer writer reads as walked around`() {
        val json = Json.parseToJsonElement(codec.sessionToJson(session())).jsonObject
        val meta = json["stations"]!!.jsonArray[0].jsonObject["meta"]!!.jsonObject
        assertEquals("TURN_OBJECT", meta["method"]!!.jsonPrimitive.content)

        // a file written before there was a choice: no "method" at all
        val old = edited("stations", 0, "meta") { it.remove("method") }
        val read = codec.sessionFromJson(old).stations[0].meta
        assertEquals(CaptureMethod.WALK_AROUND, read.method)
        assertEquals(session().stations[0].meta.copy(method = CaptureMethod.WALK_AROUND), read)

        val nothing = edited("stations", 0, "meta") { it["method"] = JsonNull }
        assertEquals(CaptureMethod.WALK_AROUND, codec.sessionFromJson(nothing).stations[0].meta.method)
        // a method of a newer writer is not a reason to lose the session
        val newer = edited("stations", 0, "meta") { it["method"] = JsonPrimitive("DRONE") }
        assertEquals(CaptureMethod.WALK_AROUND, codec.sessionFromJson(newer).stations[0].meta.method)
        val turned = edited("stations", 2, "meta") { it["method"] = JsonPrimitive("TURN_OBJECT") }
        assertEquals(CaptureMethod.TURN_OBJECT, codec.sessionFromJson(turned).stations[2].meta.method)
    }

    @Test
    fun `texts that are not a session are refused`() {
        fun refused(json: String, vararg words: String) {
            val e = assertFailsWith<IllegalArgumentException> { codec.sessionFromJson(json) }
            val message = assertNotNull(e.message)
            for (word in words) assertTrue(word in message, "\"$message\" does not mention \"$word\"")
        }
        refused("", "not JSON")
        refused("{\"format\":", "not JSON")
        refused("[1, 2, 3]", "not an object")
        refused("\"liana-mapper-session\"", "not an object")
        refused("{}", "format")
        refused("{\"format\":\"something-else\",\"version\":1}", "something-else")
        refused(edited { it["format"] = JsonPrimitive(7) }, "format")
        refused(edited { it.remove("version") }, "version")
        refused(edited { it["version"] = JsonPrimitive(2) }, "version 2")
        refused(edited { it["version"] = JsonPrimitive(0) }, "version 0")
        refused(edited { it["version"] = JsonPrimitive("1") }, "version")
        // the fields without which there is no session
        refused(edited { it.remove("name") }, "session.name")
        refused(edited { it.remove("ledCount") }, "session.ledCount")
        refused(edited { it["ledCount"] = JsonPrimitive(2.5) }, "session.ledCount")
        refused(edited { it["ledCount"] = JsonPrimitive("200") }, "session.ledCount")
        refused(edited { it.remove("intrinsics") }, "session.intrinsics")
        refused(edited { it["stations"] = JsonPrimitive(3) }, "session.stations")
        refused(edited { it["stations"] = JsonArray(listOf(JsonPrimitive(3))) }, "session.stations")
        refused(edited("intrinsics") { it.remove("fx") }, "session.intrinsics.fx")
        refused(edited("intrinsics") { it["width"] = JsonPrimitive(true) }, "session.intrinsics.width")
        refused(edited("stations", 1) { it.remove("id") }, "session.stations[1].id")
        refused(edited("stations", 0, "observations", 1) { it.remove("led") }, "session.stations[0].observations[1].led")
        refused(edited("stations", 0, "observations", 1) { it["x"] = JsonPrimitive("12") }, "observations[1].x")
        refused(edited("stations", 0, "observations", 1) { it["ambiguous"] = JsonPrimitive(1) }, "observations[1].ambiguous")
        refused(edited("stations", 0) { it["upInCamera"] = JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))) }, "upInCamera")
        refused(edited("stations", 0, "meta") { it["exposureNs"] = JsonPrimitive(1.5) }, "meta.exposureNs")
        refused(edited("reconstruction", "leds", 0) { it["status"] = JsonPrimitive("TRIPLE_VIEW") }, "leds[0].status", "MULTI_VIEW")
        refused(edited("reconstruction", "stations", 0, "pose") { it["r"] = JsonArray(List(8) { JsonPrimitive(0) }) }, "pose.r")
        refused(edited("reconstruction") { it.remove("guidance") }, "session.reconstruction.guidance")
        refused(edited("reconstruction", "guidance", "advice", 0) { it["kind"] = JsonPrimitive("DANCE") }, "advice[0].kind")
        refused(edited("reconstruction", "axis") { it.remove("winding") }, "axis.winding")
    }

    @Test
    fun `saving a session is fast enough to do after every station`() {
        // twelve stations of a long garland
        val observations = List(700) { LedObservation(it, 100.0 + it, 200.5 + it / 3.0, 0.4, 0.5, 9, it % 50 == 0) }
        val big = session().copy(
            ledCount = 1024,
            stations = List(12) { StationCapture(it + 1, observations, Vec3(0.0, -1.0, 0.0)) },
            reconstruction = reconstruction().copy(
                ledCount = 1024,
                leds = List(1024) { LedPoint(it, Vec3(0.1, 0.2, 0.3), LedStatus.MULTI_VIEW, 5, 4, 0.5, 0.01) },
            ),
        )
        var json = ""
        var back: MappingSession? = null
        var writeMs = Double.MAX_VALUE
        var readMs = Double.MAX_VALUE
        repeat(5) {
            val t0 = System.nanoTime()
            json = codec.sessionToJson(big)
            val t1 = System.nanoTime()
            back = codec.sessionFromJson(json)
            val t2 = System.nanoTime()
            writeMs = minOf(writeMs, (t1 - t0) / 1e6)
            readMs = minOf(readMs, (t2 - t1) / 1e6)
        }
        println("timing: session JSON of 12 stations x 700 observations, 1024 LEDs: ${json.length / 1024} KiB, write ${"%.1f".format(writeMs)} ms, read ${"%.1f".format(readMs)} ms")
        assertEquals(12 * 700, back!!.stations.sumOf { it.observations.size })
        assertTrue(writeMs < 500 && readMs < 500)
    }
}
