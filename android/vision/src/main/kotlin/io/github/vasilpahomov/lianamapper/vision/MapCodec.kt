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
import io.github.vasilpahomov.lianamapper.base.model.LMAP_FLAG_Z_AXIS
import io.github.vasilpahomov.lianamapper.base.model.LMAP_FLAG_Z_UP
import io.github.vasilpahomov.lianamapper.base.model.LMAP_HEADER_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LMAP_RECORD_SIZE
import io.github.vasilpahomov.lianamapper.base.model.LedMap
import io.github.vasilpahomov.lianamapper.base.model.LedMapEntry
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.MapCodec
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The file formats of the map: `ledmap.bin` (docs/mapping.md, section 3), the session as JSON and the CSV export.
 *
 * The session JSON is an object with "format" = [SESSION_FORMAT] and "version" = [SESSION_VERSION] followed by
 * the fields of MappingSession under their Kotlin names; nested objects likewise, enums by name, vectors as
 * [x, y, z], a pose as {"r": nine numbers row by row, "t": [x, y, z]}. A number that is not finite is null.
 * Reading ignores fields it does not know and takes the default of a field that is missing, except for the
 * fields without which there is no session.
 */
class DefaultMapCodec : MapCodec {

    // -------------------------------------------------------------------------------------------- ledmap.bin

    override fun toLedMap(reconstruction: Reconstruction): LedMap {
        val entries = ArrayList<LedMapEntry>(reconstruction.ledCount)
        for (i in 0 until reconstruction.ledCount) {
            // entry i is LED i; a list that is short or out of order still gives a file of ledCount records
            val led = reconstruction.leds.getOrNull(i)?.takeIf { it.index == i } ?: reconstruction.leds.firstOrNull { it.index == i }
            val position = led?.position
            entries += if (led == null || position == null || !position.isFinite || led.status == LedStatus.UNKNOWN) {
                LedMapEntry(Vec3.ZERO, LedStatus.UNKNOWN, 0)
            } else {
                LedMapEntry(position, led.status, led.usedViews.coerceIn(0, 255))
            }
        }
        return LedMap(entries, zIsUp = true, zIsAxis = reconstruction.axis != null)
    }

    override fun encodeLmap(map: LedMap): ByteArray {
        val count = map.entries.size
        require(count in 1..MAX_COUNT) { "a map file holds 1..$MAX_COUNT LEDs, got $count" }
        val out = ByteArray(LMAP_HEADER_SIZE + LMAP_RECORD_SIZE * count)
        for (i in MAGIC.indices) out[i] = MAGIC[i].code.toByte()
        out[4] = LMAP_VERSION.toByte()
        out[5] = ((if (map.zIsUp) LMAP_FLAG_Z_UP else 0) or (if (map.zIsAxis) LMAP_FLAG_Z_AXIS else 0)).toByte()
        putU16(out, 6, count)
        putU16(out, 8, LMAP_RECORD_SIZE)
        // bytes 10..15 are reserved and stay zero
        var at = LMAP_HEADER_SIZE
        for ((i, entry) in map.entries.withIndex()) {
            val known = entry.status != LedStatus.UNKNOWN
            if (known) {
                require(entry.position.isFinite) { "LED $i has a position that is not finite" }
                putI16(out, at, quantize(entry.position.x))
                putI16(out, at + 2, quantize(entry.position.y))
                putI16(out, at + 4, quantize(entry.position.z))
            }
            out[at + 6] = entry.status.code.toByte()
            out[at + 7] = (if (known) entry.views.coerceIn(0, 255) else 0).toByte()
            at += LMAP_RECORD_SIZE
        }
        return out
    }

    override fun decodeLmap(bytes: ByteArray): LedMap {
        require(bytes.size >= LMAP_HEADER_SIZE) { "not a map file: ${bytes.size} bytes, the header alone has $LMAP_HEADER_SIZE" }
        for (i in MAGIC.indices) require(bytes[i] == MAGIC[i].code.toByte()) { "not a map file: it does not start with \"$MAGIC\"" }
        val version = bytes[4].toInt() and 0xFF
        require(version == LMAP_VERSION) { "map file version $version is not supported (only $LMAP_VERSION)" }
        val flags = bytes[5].toInt() and 0xFF
        val count = getU16(bytes, 6)
        val recordSize = getU16(bytes, 8)
        require(recordSize == LMAP_RECORD_SIZE) { "map file record size $recordSize, expected $LMAP_RECORD_SIZE" }
        require(count >= 1) { "map file without LEDs" }
        val expected = LMAP_HEADER_SIZE + LMAP_RECORD_SIZE * count
        require(bytes.size == expected) { "map file of $count LEDs must have $expected bytes, got ${bytes.size}" }
        val entries = ArrayList<LedMapEntry>(count)
        var at = LMAP_HEADER_SIZE
        for (i in 0 until count) {
            val quality = bytes[at + 6].toInt() and 0xFF
            require(quality <= LedStatus.MULTI_VIEW.code) { "LED $i has the unknown quality $quality" }
            val position = Vec3(getI16(bytes, at) / SCALE, getI16(bytes, at + 2) / SCALE, getI16(bytes, at + 4) / SCALE)
            entries += LedMapEntry(position, LedStatus.ofCode(quality), bytes[at + 7].toInt() and 0xFF)
            at += LMAP_RECORD_SIZE
        }
        return LedMap(entries, zIsUp = flags and LMAP_FLAG_Z_UP != 0, zIsAxis = flags and LMAP_FLAG_Z_AXIS != 0)
    }

    /** Canonical coordinates are within -1..1; a value outside (which would not be canonical) is stored at the limit. */
    private fun quantize(v: Double): Int = (v.coerceIn(-1.0, 1.0) * SCALE).roundToInt()

    private fun putU16(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte()
        out[at + 1] = (v shr 8).toByte()
    }

    private fun putI16(out: ByteArray, at: Int, v: Int) = putU16(out, at, v and 0xFFFF)

    private fun getU16(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun getI16(bytes: ByteArray, at: Int): Int = getU16(bytes, at).toShort().toInt()

    // ---------------------------------------------------------------------------------------------------- CSV

    override fun toCsv(reconstruction: Reconstruction): String {
        val out = StringBuilder("index,x,y,z,status,views,sigma\n")
        for (led in reconstruction.leds) {
            val p = led.position
            out.append(led.index).append(',')
            if (p != null && p.isFinite && led.status != LedStatus.UNKNOWN) {
                out.append(decimal(p.x)).append(',').append(decimal(p.y)).append(',').append(decimal(p.z))
            } else {
                out.append(",,")
            }
            out.append(',').append(led.status.name).append(',').append(led.usedViews).append(',')
            if (led.sigma.isFinite()) out.append(decimal(led.sigma))
            out.append('\n')
        }
        return out.toString()
    }

    /** Six decimals with a point, whatever the locale of the phone. */
    private fun decimal(v: Double): String = String.format(Locale.ROOT, "%.6f", v)

    // --------------------------------------------------------------------------------------------------- JSON

    override fun sessionToJson(session: MappingSession): String = obj(
        "format" to JsonPrimitive(SESSION_FORMAT),
        "version" to JsonPrimitive(SESSION_VERSION),
        "name" to JsonPrimitive(session.name),
        "createdAtMs" to JsonPrimitive(session.createdAtMs),
        "deviceName" to JsonPrimitive(session.deviceName),
        "ledCount" to JsonPrimitive(session.ledCount),
        "intrinsics" to intrinsics(session.intrinsics),
        "stations" to JsonArray(session.stations.map(::station)),
        "reconstruction" to (session.reconstruction?.let(::reconstruction) ?: JsonNull),
    ).toString()

    override fun sessionFromJson(json: String): MappingSession {
        val root = try {
            Json.parseToJsonElement(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("not a session: the text is not JSON (${e.message})", e)
        }
        require(root is JsonObject) { "not a session: the JSON is not an object" }
        val r = Reader(root, "session")
        val format = r.stringOr("format", "")
        require(format == SESSION_FORMAT) { "not a session: \"format\" is \"$format\", expected \"$SESSION_FORMAT\"" }
        val version = r.int("version")
        require(version in 1..SESSION_VERSION) { "session version $version is not supported (up to $SESSION_VERSION)" }
        return MappingSession(
            name = r.string("name"),
            createdAtMs = r.long("createdAtMs"),
            deviceName = r.string("deviceName"),
            ledCount = r.int("ledCount"),
            intrinsics = readIntrinsics(r.child("intrinsics")),
            stations = r.objects("stations").map(::readStation),
            reconstruction = r.childOrNull("reconstruction")?.let(::readReconstruction),
        )
    }

    private fun intrinsics(v: CameraIntrinsics) = obj(
        "width" to JsonPrimitive(v.width),
        "height" to JsonPrimitive(v.height),
        "fx" to num(v.fx),
        "fy" to num(v.fy),
        "cx" to num(v.cx),
        "cy" to num(v.cy),
    )

    private fun readIntrinsics(r: Reader) = CameraIntrinsics(
        width = r.int("width"),
        height = r.int("height"),
        fx = r.double("fx"),
        fy = r.double("fy"),
        cx = r.double("cx"),
        cy = r.double("cy"),
    )

    private fun station(v: StationCapture) = obj(
        "id" to JsonPrimitive(v.id),
        "observations" to JsonArray(v.observations.map(::observation)),
        "upInCamera" to vec(v.upInCamera),
        "diagnostics" to diagnostics(v.diagnostics),
        "meta" to meta(v.meta),
    )

    private fun readStation(r: Reader) = StationCapture(
        id = r.int("id"),
        observations = r.objects("observations").map(::readObservation),
        upInCamera = r.vecOrNull("upInCamera"),
        diagnostics = r.childOrNull("diagnostics")?.let(::readDiagnostics) ?: StationDiagnostics(),
        meta = r.childOrNull("meta")?.let(::readMeta) ?: StationMeta(),
    )

    private fun observation(v: LedObservation) = obj(
        "led" to JsonPrimitive(v.led),
        "x" to num(v.x),
        "y" to num(v.y),
        "sigmaPx" to num(v.sigmaPx),
        "peak" to num(v.peak),
        "areaPx" to JsonPrimitive(v.areaPx),
        "ambiguous" to JsonPrimitive(v.ambiguous),
    )

    private fun readObservation(r: Reader): LedObservation {
        val d = LedObservation(0, 0.0, 0.0)
        return LedObservation(
            led = r.int("led"),
            x = r.double("x"),
            y = r.double("y"),
            sigmaPx = r.doubleOr("sigmaPx", d.sigmaPx),
            peak = r.doubleOr("peak", d.peak),
            areaPx = r.intOr("areaPx", d.areaPx),
            ambiguous = r.booleanOr("ambiguous", d.ambiguous),
        )
    }

    private fun diagnostics(v: StationDiagnostics) = obj(
        "peaksInReference" to JsonPrimitive(v.peaksInReference),
        "ledsDecoded" to JsonPrimitive(v.ledsDecoded),
        "ledsNeeded" to JsonPrimitive(v.ledsNeeded),
        "driftPx" to num(v.driftPx),
        "maxShiftPx" to num(v.maxShiftPx),
        "registrationResidualPx" to num(v.registrationResidualPx),
        "retriedFrames" to JsonPrimitive(v.retriedFrames),
        "invalidShare" to num(v.invalidShare),
        "worstBothLitShare" to num(v.worstBothLitShare),
        "worstNeitherLitShare" to num(v.worstNeitherLitShare),
        "clippedPeakShare" to num(v.clippedPeakShare),
        "medianPeak" to num(v.medianPeak),
        "backgroundLevel" to num(v.backgroundLevel),
        "medianCoreRadiusPx" to num(v.medianCoreRadiusPx),
        "ambiguousLeds" to JsonPrimitive(v.ambiguousLeds),
        "problems" to JsonArray(v.problems.map { JsonPrimitive(it.name) }),
    )

    private fun readDiagnostics(r: Reader): StationDiagnostics {
        val d = StationDiagnostics()
        return StationDiagnostics(
            peaksInReference = r.intOr("peaksInReference", d.peaksInReference),
            ledsDecoded = r.intOr("ledsDecoded", d.ledsDecoded),
            ledsNeeded = r.intOr("ledsNeeded", d.ledsNeeded),
            driftPx = r.doubleOr("driftPx", d.driftPx),
            maxShiftPx = r.doubleOr("maxShiftPx", d.maxShiftPx),
            registrationResidualPx = r.doubleOr("registrationResidualPx", d.registrationResidualPx),
            retriedFrames = r.intOr("retriedFrames", d.retriedFrames),
            invalidShare = r.doubleOr("invalidShare", d.invalidShare),
            worstBothLitShare = r.doubleOr("worstBothLitShare", d.worstBothLitShare),
            worstNeitherLitShare = r.doubleOr("worstNeitherLitShare", d.worstNeitherLitShare),
            clippedPeakShare = r.doubleOr("clippedPeakShare", d.clippedPeakShare),
            medianPeak = r.doubleOr("medianPeak", d.medianPeak),
            backgroundLevel = r.doubleOr("backgroundLevel", d.backgroundLevel),
            medianCoreRadiusPx = r.doubleOr("medianCoreRadiusPx", d.medianCoreRadiusPx),
            ambiguousLeds = r.intOr("ambiguousLeds", d.ambiguousLeds),
            problems = r.enums("problems", StationProblem.entries),
        )
    }

    private fun meta(v: StationMeta) = obj(
        "level" to JsonPrimitive(v.level),
        "exposureNs" to JsonPrimitive(v.exposureNs),
        "iso" to JsonPrimitive(v.iso),
        "manualExposure" to JsonPrimitive(v.manualExposure),
        "focalLengthMm" to num(v.focalLengthMm),
        "physicalCameraId" to JsonPrimitive(v.physicalCameraId),
        "gravitySpreadDeg" to num(v.gravitySpreadDeg),
        "headingDeg" to num(v.headingDeg),
        "durationMs" to JsonPrimitive(v.durationMs),
        "framesTaken" to JsonPrimitive(v.framesTaken),
        "method" to JsonPrimitive(v.method.name),
    )

    private fun readMeta(r: Reader): StationMeta {
        val d = StationMeta()
        return StationMeta(
            level = r.intOr("level", d.level),
            exposureNs = r.longOr("exposureNs", d.exposureNs),
            iso = r.intOr("iso", d.iso),
            manualExposure = r.booleanOr("manualExposure", d.manualExposure),
            focalLengthMm = r.doubleOr("focalLengthMm", d.focalLengthMm),
            physicalCameraId = r.stringOr("physicalCameraId", d.physicalCameraId),
            gravitySpreadDeg = r.doubleOr("gravitySpreadDeg", d.gravitySpreadDeg),
            headingDeg = r.doubleOr("headingDeg", d.headingDeg),
            durationMs = r.longOr("durationMs", d.durationMs),
            framesTaken = r.intOr("framesTaken", d.framesTaken),
            // a session written before the method was chosen was walked around
            method = r.enumOr("method", CaptureMethod.entries, d.method),
        )
    }

    private fun reconstruction(v: Reconstruction) = obj(
        "ledCount" to JsonPrimitive(v.ledCount),
        "leds" to JsonArray(v.leds.map(::ledPoint)),
        "stations" to JsonArray(v.stations.map(::stationPose)),
        "axis" to (v.axis?.let(::axis) ?: JsonNull),
        "stats" to stats(v.stats),
        "guidance" to guidance(v.guidance),
    )

    private fun readReconstruction(r: Reader) = Reconstruction(
        ledCount = r.int("ledCount"),
        leds = r.objects("leds").map(::readLedPoint),
        stations = r.objects("stations").map(::readStationPose),
        axis = r.childOrNull("axis")?.let(::readAxis),
        stats = r.childOrNull("stats")?.let(::readStats) ?: ReconStats(),
        guidance = readGuidance(r.child("guidance")),
    )

    private fun ledPoint(v: LedPoint) = obj(
        "index" to JsonPrimitive(v.index),
        "position" to vec(v.position),
        "status" to JsonPrimitive(v.status.name),
        "seenBy" to JsonPrimitive(v.seenBy),
        "usedViews" to JsonPrimitive(v.usedViews),
        "reprojErrorPx" to num(v.reprojErrorPx),
        "sigma" to num(v.sigma),
    )

    private fun readLedPoint(r: Reader) = LedPoint(
        index = r.int("index"),
        position = r.vecOrNull("position"),
        status = r.enum("status", LedStatus.entries),
        seenBy = r.intOr("seenBy", 0),
        usedViews = r.intOr("usedViews", 0),
        reprojErrorPx = r.doubleOr("reprojErrorPx", Double.NaN),
        sigma = r.doubleOr("sigma", Double.NaN),
    )

    private fun stationPose(v: StationPose) = obj(
        "stationId" to JsonPrimitive(v.stationId),
        "registered" to JsonPrimitive(v.registered),
        "pose" to (v.pose?.let { obj("r" to JsonArray(it.r.toArray().map(::num)), "t" to vec(it.t)) } ?: JsonNull),
        "azimuthDeg" to (v.azimuthDeg?.let(::num) ?: JsonNull),
        "observations" to JsonPrimitive(v.observations),
        "sharedLeds" to JsonPrimitive(v.sharedLeds),
        "inliers" to JsonPrimitive(v.inliers),
        "rmsPx" to num(v.rmsPx),
    )

    private fun readStationPose(r: Reader): StationPose {
        val pose = r.childOrNull("pose")?.let {
            val rotation = it.doubles("r")
            require(rotation.size == 9) { "${it.path}.r: 9 numbers expected, got ${rotation.size}" }
            Pose(Mat3.of(rotation), it.vec("t"))
        }
        return StationPose(
            stationId = r.int("stationId"),
            registered = r.boolean("registered"),
            pose = pose,
            azimuthDeg = r.finiteOrNull("azimuthDeg"),
            observations = r.intOr("observations", 0),
            sharedLeds = r.intOr("sharedLeds", 0),
            inliers = r.intOr("inliers", 0),
            rmsPx = r.doubleOr("rmsPx", Double.NaN),
        )
    }

    private fun axis(v: AxisFit) = obj(
        "c0" to num(v.c0),
        "c1" to num(v.c1),
        "c2" to num(v.c2),
        "relativeResidual" to num(v.relativeResidual),
        "winding" to JsonPrimitive(v.winding),
    )

    private fun readAxis(r: Reader) = AxisFit(
        c0 = r.double("c0"),
        c1 = r.double("c1"),
        c2 = r.double("c2"),
        relativeResidual = r.double("relativeResidual"),
        winding = r.int("winding"),
    )

    private fun stats(v: ReconStats) = obj(
        "ledCount" to JsonPrimitive(v.ledCount),
        "seen" to JsonPrimitive(v.seen),
        "multiView" to JsonPrimitive(v.multiView),
        "twoViews" to JsonPrimitive(v.twoViews),
        "singleView" to JsonPrimitive(v.singleView),
        "interpolated" to JsonPrimitive(v.interpolated),
        "unknown" to JsonPrimitive(v.unknown),
        "stationsTotal" to JsonPrimitive(v.stationsTotal),
        "stationsRegistered" to JsonPrimitive(v.stationsRegistered),
        "observationsTotal" to JsonPrimitive(v.observationsTotal),
        "rejectedObservations" to JsonPrimitive(v.rejectedObservations),
        "rmsReprojPx" to num(v.rmsReprojPx),
        "medianRelError" to num(v.medianRelError),
        "p90RelError" to num(v.p90RelError),
        "modelHeight" to num(v.modelHeight),
        "focalPx" to num(v.focalPx),
        "focalInitialPx" to num(v.focalInitialPx),
        "gravitySpreadDeg" to num(v.gravitySpreadDeg),
        "warnings" to JsonArray(v.warnings.map { JsonPrimitive(it.name) }),
    )

    private fun readStats(r: Reader): ReconStats {
        val d = ReconStats()
        return ReconStats(
            ledCount = r.intOr("ledCount", d.ledCount),
            seen = r.intOr("seen", d.seen),
            multiView = r.intOr("multiView", d.multiView),
            twoViews = r.intOr("twoViews", d.twoViews),
            singleView = r.intOr("singleView", d.singleView),
            interpolated = r.intOr("interpolated", d.interpolated),
            unknown = r.intOr("unknown", d.unknown),
            stationsTotal = r.intOr("stationsTotal", d.stationsTotal),
            stationsRegistered = r.intOr("stationsRegistered", d.stationsRegistered),
            observationsTotal = r.intOr("observationsTotal", d.observationsTotal),
            rejectedObservations = r.intOr("rejectedObservations", d.rejectedObservations),
            rmsReprojPx = r.doubleOr("rmsReprojPx", d.rmsReprojPx),
            medianRelError = r.doubleOr("medianRelError", d.medianRelError),
            p90RelError = r.doubleOr("p90RelError", d.p90RelError),
            modelHeight = r.doubleOr("modelHeight", d.modelHeight),
            focalPx = r.doubleOr("focalPx", d.focalPx),
            focalInitialPx = r.doubleOr("focalInitialPx", d.focalInitialPx),
            gravitySpreadDeg = r.doubleOr("gravitySpreadDeg", d.gravitySpreadDeg),
            warnings = r.enums("warnings", ReconWarning.entries),
        )
    }

    private fun guidance(v: Guidance) = obj(
        "advice" to JsonArray(
            v.advice.map {
                obj("kind" to JsonPrimitive(it.kind.name), "degrees" to num(it.degrees), "stationId" to JsonPrimitive(it.stationId))
            },
        ),
        "complete" to JsonPrimitive(v.complete),
        "sectorCoverage" to JsonArray(v.sectorCoverage.map(::num)),
        "recommendedAzimuthDeg" to (v.recommendedAzimuthDeg?.let(::num) ?: JsonNull),
        "maxStepDeg" to num(v.maxStepDeg),
    )

    private fun readGuidance(r: Reader): Guidance {
        val coverage = if (r.has("sectorCoverage")) r.doubles("sectorCoverage") else DoubleArray(GUIDANCE_SECTORS) { Double.NaN }
        return Guidance(
            advice = r.objects("advice").map {
                Advice(it.enum("kind", AdviceKind.entries), it.doubleOr("degrees", Double.NaN), it.intOr("stationId", -1))
            },
            complete = r.boolean("complete"),
            sectorCoverage = coverage,
            recommendedAzimuthDeg = r.finiteOrNull("recommendedAzimuthDeg"),
            maxStepDeg = r.doubleOr("maxStepDeg", 40.0),
        )
    }

    private fun obj(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*fields))

    private fun num(v: Double): JsonElement = if (v.isFinite()) JsonPrimitive(v) else JsonNull

    private fun vec(v: Vec3?): JsonElement = if (v == null) JsonNull else JsonArray(listOf(num(v.x), num(v.y), num(v.z)))

    /** One JSON object being read; [path] names it in error messages. */
    private class Reader(private val json: JsonObject, val path: String) {
        fun has(key: String): Boolean = json[key].let { it != null && it !is JsonNull }

        private fun fail(key: String, expected: String): Nothing =
            throw IllegalArgumentException("$path.$key: $expected expected, found ${json[key] ?: "nothing"}")

        private fun primitive(key: String): JsonPrimitive? = json[key] as? JsonPrimitive

        /** A number; null (a value that was not finite when written) is NaN. */
        fun double(key: String): Double {
            val e = json[key] ?: fail(key, "a number")
            if (e is JsonNull) return Double.NaN
            val p = e as? JsonPrimitive
            if (p == null || p.isString) fail(key, "a number")
            return p.doubleOrNull ?: fail(key, "a number")
        }

        fun doubleOr(key: String, default: Double): Double = if (json[key] == null) default else double(key)

        /** A number, or null where the field is null or missing. */
        fun finiteOrNull(key: String): Double? = if (has(key)) double(key) else null

        fun int(key: String): Int = primitive(key)?.takeUnless { it.isString }?.intOrNull ?: fail(key, "an integer")
        fun intOr(key: String, default: Int): Int = if (json[key] == null) default else int(key)
        fun long(key: String): Long = primitive(key)?.takeUnless { it.isString }?.longOrNull ?: fail(key, "an integer")
        fun longOr(key: String, default: Long): Long = if (json[key] == null) default else long(key)
        fun boolean(key: String): Boolean = primitive(key)?.takeUnless { it.isString }?.booleanOrNull ?: fail(key, "true or false")
        fun booleanOr(key: String, default: Boolean): Boolean = if (json[key] == null) default else boolean(key)
        fun string(key: String): String = primitive(key)?.takeIf { it.isString }?.content ?: fail(key, "a string")
        fun stringOr(key: String, default: String): String = if (json[key] == null) default else string(key)

        fun child(key: String): Reader = childOrNull(key) ?: fail(key, "an object")

        fun childOrNull(key: String): Reader? {
            val e = json[key]
            if (e == null || e is JsonNull) return null
            return Reader(e as? JsonObject ?: fail(key, "an object"), "$path.$key")
        }

        private fun array(key: String): JsonArray = json[key] as? JsonArray ?: fail(key, "an array")

        fun objects(key: String): List<Reader> = array(key).mapIndexed { i, e ->
            Reader(e as? JsonObject ?: fail(key, "an array of objects"), "$path.$key[$i]")
        }

        fun doubles(key: String): DoubleArray {
            val a = array(key)
            return DoubleArray(a.size) { i ->
                val e = a[i]
                if (e is JsonNull) Double.NaN
                else (e as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: fail(key, "an array of numbers")
            }
        }

        fun vec(key: String): Vec3 {
            val v = doubles(key)
            if (v.size != 3) fail(key, "[x, y, z]")
            return Vec3(v[0], v[1], v[2])
        }

        fun vecOrNull(key: String): Vec3? = if (has(key)) vec(key) else null

        fun <E : Enum<E>> enum(key: String, values: List<E>): E {
            val name = string(key)
            return values.firstOrNull { it.name == name } ?: fail(key, "one of ${values.joinToString { it.name }}")
        }

        /** [default] where the field is missing or null, and for a name this version does not know. */
        fun <E : Enum<E>> enumOr(key: String, values: List<E>, default: E): E {
            if (!has(key)) return default
            val name = string(key)
            return values.firstOrNull { it.name == name } ?: default
        }

        /** Names this version does not know are skipped: a newer writer may have more of them. */
        fun <E : Enum<E>> enums(key: String, values: List<E>): List<E> {
            if (json[key] == null) return emptyList()
            return array(key).mapNotNull { e ->
                val name = (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail(key, "an array of names")
                values.firstOrNull { it.name == name }
            }
        }
    }

    companion object {
        const val SESSION_FORMAT = "liana-mapper-session"
        const val SESSION_VERSION = 1

        private const val MAGIC = "LMAP"
        private const val LMAP_VERSION = 1

        /** count is a u16 */
        private const val MAX_COUNT = 65535

        /** canonical coordinate 1.0 as stored */
        private const val SCALE = 32767.0
    }
}
