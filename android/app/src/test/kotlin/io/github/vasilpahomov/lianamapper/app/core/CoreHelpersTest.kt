package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.app.net.UnitHttpStatus
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreHelpersTest {

    // ---- masks ----

    @Test
    fun `a mask lights the given LEDs, least significant bit first`() {
        assertContentEquals(byteArrayOf(0b0000_0101, 0b1000_0000.toByte(), 0b0000_0010), ledMask(20, intArrayOf(0, 2, 15, 17)))
        // the same as the patterns of :base
        for (led in listOf(0, 7, 8, 199)) assertContentEquals(LedPattern.single(200, led), ledMask(200, intArrayOf(led)))
        assertContentEquals(LedPattern.all(13), ledMask(13, IntArray(13) { it }))
        assertContentEquals(LedPattern.none(13), ledMask(13, IntArray(0)))
    }

    @Test
    fun `a mask has a byte per eight LEDs and ignores LEDs outside the garland`() {
        assertEquals(1, ledMask(8, intArrayOf()).size)
        assertEquals(2, ledMask(9, intArrayOf()).size)
        assertEquals(0, ledMask(0, intArrayOf(0)).size)
        assertContentEquals(byteArrayOf(0b0001_0000), ledMask(5, intArrayOf(-1, 4, 5, 8, Int.MAX_VALUE, 4)))
        val mask = ledMask(150, intArrayOf(149, 3))
        assertEquals(19, mask.size)
        val pattern = LedPattern(mask, io.github.vasilpahomov.lianamapper.base.model.FrameRole.EXTRA)
        assertEquals(listOf(3, 149), (0 until 150).filter { pattern.isLit(it) })
    }

    // ---- addresses ----

    @Test
    fun `an address is four numbers of a host`() {
        assertEquals("192.168.4.1", UnitAddress.parse("192.168.4.1"))
        assertEquals("192.168.4.1", UnitAddress.parse("  192.168.4.1 "))
        assertEquals("192.168.4.1", UnitAddress.parse("192.168.004.001"))
        assertEquals("10.0.0.255", UnitAddress.parse("10.0.0.255"))
        for (bad in listOf("", "192.168.4", "192.168.4.1.5", "192.168.4.256", "192.168..1", "liana-a1b2c3.local", "192,168,4,1",
            "0.1.2.3", "127.0.0.1", "224.0.0.251", "255.255.255.255", "1.2.3.4:80", "-1.2.3.4")) {
            assertNull(UnitAddress.parse(bad), bad)
            assertFalse(UnitAddress.isValid(bad), bad)
        }
    }

    @Test
    fun `what is typed into the address field`() {
        assertEquals("192.168.4.1", UnitAddress.sanitizeInput("192,168,4,1"))
        assertEquals("192.168.4.1", UnitAddress.sanitizeInput("192.168.4.1 "))
        assertEquals("19216841", UnitAddress.sanitizeInput("192 168-4 a1"))
        assertEquals(15, UnitAddress.sanitizeInput("1234567890123456789").length)
    }

    @Test
    fun `the gateway of a unit's own access point`() {
        assertTrue(UnitAddress.isUnitAccessPoint("192.168.4.1"))
        assertFalse(UnitAddress.isUnitAccessPoint("192.168.1.1"))
        assertFalse(UnitAddress.isUnitAccessPoint(null))
    }

    // ---- session names ----

    @Test
    fun `a session is named after the local time it started`() {
        val ms = 1_764_590_400_000L // 2025-12-01T12:00:00Z
        assertEquals("2025-12-01 12:00:00", SessionNames.of(ms, ZoneId.of("UTC")))
        assertEquals("2025-12-01 15:00:00", SessionNames.of(ms, ZoneId.of("Europe/Moscow")))
        assertEquals("2025-12-01 15:00:01", SessionNames.of(ms + 1_999, ZoneId.of("Europe/Moscow")))
    }

    @Test
    fun `a session name is made unique among the unit's sessions`() {
        assertEquals("a", SessionNames.unique("a", emptyList()))
        assertEquals("a (2)", SessionNames.unique("a", listOf("a")))
        assertEquals("a (4)", SessionNames.unique("a", listOf("a", "a (2)", "a (3)", "b")))
    }

    @Test
    fun `export file names are safe for any file system`() {
        assertEquals("liana-a1b2c3-2025-12-01_12_00_00.json", SessionNames.exportFileName(listOf("liana-a1b2c3", "2025-12-01 12:00:00"), "json"))
        assertEquals("demo-x_y_.csv", SessionNames.exportFileName(listOf("demo", " x/y? "), "csv"))
        assertEquals("liana-map.zip", SessionNames.exportFileName(listOf("", " "), "zip"))
        assertEquals("Ёлка-сеанс.json", SessionNames.exportFileName(listOf("Ёлка", "сеанс"), "json"))
    }

    // ---- errors ----

    @Test
    fun `failures of the link are told apart for the user`() {
        fun error(failure: LinkFailure, detail: String = "") = errorOf(MapperLinkException(failure, detail))
        assertEquals(MapperError.UNIT_UNREACHABLE, error(LinkFailure.UNREACHABLE, "closed"))
        assertEquals(MapperError.NOT_A_UNIT, error(LinkFailure.NOT_A_UNIT, "HTTP 302"))
        assertEquals(MapperError.UNIT_BUSY, error(LinkFailure.REFUSED, "ota"))
        assertEquals(MapperError.UNIT_BUSY, error(LinkFailure.MAPPING_ENDED, "owner"))
        assertEquals(MapperError.UNIT_TIMEOUT, error(LinkFailure.TIMEOUT))
        // what OkHttpMapperLink makes of the answers of POST /api/ledmap: the status is the cause
        fun http(failure: LinkFailure, code: Int, error: String = "", detail: String = "HTTP $code $error".trim()) =
            errorOf(MapperLinkException(failure, detail, UnitHttpStatus(code, error)))
        assertEquals(MapperError.UNIT_NO_ROOM, error(LinkFailure.NO_ROOM, "space"))
        assertEquals(MapperError.UNIT_NO_ROOM, http(LinkFailure.NO_ROOM, 507, "space"))
        assertEquals(MapperError.UNIT_REJECTED_FILE, http(LinkFailure.PROTOCOL, 400, "format"))
        // "size": the file is longer than its header says; a map with too many LEDs is "space" (507) or "format"
        assertEquals(MapperError.UNIT_REJECTED_FILE, http(LinkFailure.PROTOCOL, 413, "size"))
        assertEquals(MapperError.UNIT_NO_ROOM, http(LinkFailure.PROTOCOL, 507))
        assertEquals(MapperError.UNIT_PROTOCOL, http(LinkFailure.PROTOCOL, 500))
        assertEquals(MapperError.UNIT_PROTOCOL, error(LinkFailure.PROTOCOL, "frame: {}"))
        // the status decides, not the wording of the detail
        assertEquals(MapperError.UNIT_REJECTED_FILE, http(LinkFailure.PROTOCOL, 400, detail = "anything"))
        assertEquals(MapperError.UNIT_PROTOCOL, error(LinkFailure.PROTOCOL, "HTTP 400 format"))
        val problem = problemOf(MapperLinkException(LinkFailure.PROTOCOL, "HTTP 413 size", UnitHttpStatus(413, "size")))
        assertEquals(MapperProblem(MapperError.UNIT_REJECTED_FILE, "PROTOCOL: HTTP 413 size"), problem)
        // every error has a text
        assertEquals(MapperError.entries.size, MapperError.entries.map { it.text }.toSet().size)
    }

    // ---- back stack ----

    @Test
    fun `the back stack keeps the connect screen at the bottom`() {
        val root = BackStack.ROOT
        assertEquals(Screen.Connect, root.top)
        assertFalse(root.canGoBack)
        assertEquals(root, root.pop())
        val capture = root.push(Screen.Capture)
        val live = capture.push(Screen.Viewer(ViewerSource.Live))
        assertEquals(listOf(Screen.Connect, Screen.Capture, Screen.Viewer(ViewerSource.Live)), live.screens)
        assertEquals(capture, live.pop())
        // a screen already in the stack is brought up, not stacked twice
        assertEquals(capture, live.push(Screen.Capture))
        assertEquals(root, live.push(Screen.Connect))
        assertEquals(root, live.reset())
        val saved = root.push(Screen.Viewer(ViewerSource.Saved("demo", "a")))
        assertEquals(Screen.Viewer(ViewerSource.Saved("demo", "a")), saved.top)
        assertEquals(root, live.without { it == Screen.Capture || it == Screen.Viewer(ViewerSource.Live) })
        assertEquals(root, root.without { true })
    }

    // ---- the demo preview ----

    @Test
    fun `a downscaled frame keeps the brightest pixel of each block`() {
        val data = ByteArray(5 * 3)
        data[1 * 5 + 1] = 200.toByte()
        data[0 * 5 + 2] = 7
        data[2 * 5 + 4] = 99 // in the column that is cut off
        val small = downscaleMax(LumaFrame(5, 3, data, 42L), 2)
        assertEquals(2, small.width)
        assertEquals(1, small.height)
        assertEquals(200, small.at(0, 0))
        assertEquals(7, small.at(1, 0))
        assertEquals(42L, small.timestampNs)
        assertTrue(downscaleMax(small, 1) === small)
    }

    @Test
    fun `luma becomes opaque grey`() {
        val argb = lumaToArgb(LumaFrame(2, 1, byteArrayOf(0, 255.toByte())))
        assertContentEquals(intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), argb)
    }

    // ---- room for a map ----

    @Test
    fun `a map larger than the unit's room is refused before the upload, with the real cause`() {
        assertEquals(MapperError.MAP_CANNOT_BE_STORED, mapRoomProblem(150, 0)?.error)
        assertEquals(MapperProblem(MapperError.MAP_TOO_LARGE, "300 / 299"), mapRoomProblem(300, 299))
        assertNull(mapRoomProblem(300, 300))
        assertNull(mapRoomProblem(1, 1024))
    }

    // ---- autorun ----

    @Test
    fun `a failed autorun is one line`() {
        assertEquals("autorun: FAILED no calibrated aim after 60000 ms", AutorunResult.failedLine("no calibrated aim after 60000 ms"))
        assertEquals("autorun: FAILED a b", AutorunResult.failedLine("a\nb"))
    }
}
