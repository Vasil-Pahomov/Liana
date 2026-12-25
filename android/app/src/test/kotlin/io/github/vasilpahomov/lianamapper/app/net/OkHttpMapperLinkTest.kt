package io.github.vasilpahomov.lianamapper.app.net

import io.github.vasilpahomov.lianamapper.app.core.MapperError
import io.github.vasilpahomov.lianamapper.app.core.errorOf
import io.github.vasilpahomov.lianamapper.app.net.FakeUnit.Companion.op
import io.github.vasilpahomov.lianamapper.app.net.FakeUnit.Companion.seq
import io.github.vasilpahomov.lianamapper.base.rig.DeviceInfo
import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse

/** The protocol of docs/mapping.md, section 2, against a scripted unit. */
class OkHttpMapperLinkTest {
    private val unit = FakeUnit()
    private val links = ArrayList<OkHttpMapperLink>()

    @AfterTest
    fun tearDown() {
        links.forEach { it.close() }
        unit.close()
    }

    private fun link(clock: MapperClock = MapperClock { System.nanoTime() }, ackTimeoutMs: Long = 400) =
        unit.link(clock, ackTimeoutMs).also { links += it }

    /** Real time and real sockets: a test that hangs is stopped after 20 s. */
    private fun linkTest(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    private suspend fun failureOf(block: suspend () -> Unit): MapperLinkException =
        assertFailsWith<MapperLinkException> { block() }

    /** Subscribes at once, so that an event sent right after is not missed. */
    private fun CoroutineScope.nextEvent(link: OkHttpMapperLink): Deferred<LinkEvent> =
        async(start = CoroutineStart.UNDISPATCHED) { link.events.first() }

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    // ---- GET /api/info ----

    @Test
    fun `info reads what the unit says about itself`() = linkTest {
        unit.onRequest = {
            json(
                """{"device":"liana","api":1,"name":"liana-a1b2c3","fw":"1.4.0","leds":200,"maxLeds":1024,""" +
                    """"brightness":100,"ws":81,"mapping":false,"map":{"present":true,"count":200,"maxCount":1024}}"""
            )
        }
        val info = link().info()
        assertEquals(
            DeviceInfo(
                name = "liana-a1b2c3", ledCount = 200, api = 1, firmware = "1.4.0",
                mapPresent = true, mapCount = 200, mapMaxCount = 1024,
            ),
            info,
        )
        val request = unit.nextRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/info", request.path)
    }

    @Test
    fun `info of a unit that cannot store a map`() = linkTest {
        unit.onRequest = { json("""{"device":"liana","api":2,"name":"liana-01","leds":50,"map":{"present":false,"count":0,"maxCount":0}}""") }
        val info = link().info()
        assertEquals(DeviceInfo(name = "liana-01", ledCount = 50, api = 2), info)
    }

    @Test
    fun `the WebSocket port announced by info is used`() = linkTest {
        // a port nothing listens on
        val closedPort = ServerSocket(0).use { it.localPort }
        val link = OkHttpMapperLink(
            unit.client, FakeUnit.HOST, { System.nanoTime() },
            httpPort = unit.server.port, wsPort = closedPort, options = FakeUnit.options(),
        ).also { links += it }
        unit.onRequest = { json("""{"device":"liana","api":1,"name":"liana-01","leds":200,"ws":${unit.server.port}}""") }
        link.info()
        assertEquals(200, link.begin().ledCount)
    }

    @Test
    fun `old firmware answers 302 with a page and is not a unit`() = linkTest {
        unit.onRequest = { MockResponse().setResponseCode(302).setHeader("Content-Type", "text/html").setBody("<html><body>Liana</body></html>") }
        assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link().info() }.failure)
    }

    @Test
    fun `a redirect is not followed`() = linkTest {
        unit.onRequest = { request ->
            if (request.path == "/api/info") {
                MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere").setBody("")
            } else {
                // what following the redirect would find
                json("""{"device":"liana","api":1,"name":"liana-01","leds":200}""")
            }
        }
        assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link().info() }.failure)
        assertEquals("/api/info", unit.nextRequest().path)
        assertNull(unit.requests.poll(300, TimeUnit.MILLISECONDS), "the redirect was followed")
    }

    @Test
    fun `answers that are not the info of a unit`() = linkTest {
        val link = link()
        for (body in listOf(
            "<html>hello</html>",
            "[1,2,3]",
            """{"device":"lamp","api":1,"leds":10}""",
            """{"device":"liana","api":0,"leds":10}""",
            """{"device":"liana","leds":10}""",
            """{"api":1,"leds":10}""",
        )) {
            unit.onRequest = { MockResponse().setResponseCode(200).setBody(body) }
            assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link.info() }.failure, body)
        }
        unit.onRequest = { json("""{"error":"x"}""", code = 404) }
        assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link.info() }.failure)
        // a unit, but its answer lacks what the app cannot do without
        unit.onRequest = { json("""{"device":"liana","api":1,"name":"liana-01"}""") }
        assertEquals(LinkFailure.PROTOCOL, failureOf { link.info() }.failure)
    }

    @Test
    fun `nothing at the address is UNREACHABLE`() = linkTest {
        val closedPort = ServerSocket(0).use { it.localPort }
        val link = OkHttpMapperLink(
            unit.client, FakeUnit.HOST, { System.nanoTime() },
            httpPort = closedPort, wsPort = closedPort, options = FakeUnit.options(),
        ).also { links += it }
        assertEquals(LinkFailure.UNREACHABLE, failureOf { link.info() }.failure)
        assertEquals(LinkFailure.UNREACHABLE, failureOf { link.begin() }.failure)
        assertEquals(LinkFailure.UNREACHABLE, failureOf { link.downloadMap() }.failure)
    }

    @Test
    fun `only IPv4 literals are accepted as the address`() {
        assertTrue(OkHttpMapperLink.isIpv4Literal("192.168.4.1"))
        assertTrue(OkHttpMapperLink.isIpv4Literal("10.0.0.255"))
        for (bad in listOf("liana-a1b2c3.local", "192.168.4", "192.168.4.256", "192.168.4.1:80", "fe80::1", "", " 192.168.4.1")) {
            assertFalse(OkHttpMapperLink.isIpv4Literal(bad), bad)
        }
        assertFailsWith<IllegalArgumentException> { OkHttpMapperLink(unit.client, "liana.local", { 0L }) }
    }

    @Test
    fun `every request takes the client of the moment`() = linkTest {
        // what WifiBinding does when the Wi-Fi network changes: a new client, bound to the new network
        fun marked(mark: String) = unit.client.newBuilder()
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("X-Client", mark).build()) }
            .build()
        var current = marked("first")
        val link = OkHttpMapperLink(
            clients = { current }, host = FakeUnit.HOST, clock = { System.nanoTime() },
            httpPort = unit.server.port, wsPort = unit.server.port, options = FakeUnit.options(),
        ).also { links += it }
        unit.onRequest = { json("""{"device":"liana","api":1,"name":"liana-01","leds":200}""") }
        link.info()
        assertEquals("first", unit.nextRequest().getHeader("X-Client"))
        current = marked("second")
        link.info()
        assertEquals("second", unit.nextRequest().getHeader("X-Client"))
    }

    // ---- begin ----

    @Test
    fun `begin opens the socket and returns the parameters of the unit`() = linkTest {
        val link = link()
        assertFalse(link.isConnected)
        val params = link.begin()
        assertEquals(MappingParams(ledCount = 200, maxLevel = 100, showMs = 1, timeoutMs = 15000), params)
        assertTrue(link.isConnected)
        assertTrue(link.isMapping)
        val message = unit.nextMessage()
        assertEquals("""{"cmd":"map","op":"begin"}""", message.toString())
        // again while mapping: harmless, and no second connection
        assertEquals(params, link.begin())
        assertEquals(1, unit.sockets.size)
    }

    @Test
    fun `a refused begin carries the reason of the unit`() = linkTest {
        unit.onMessage = { ws, _ -> ws.send("""{"type":"map","op":"begin","ok":false,"error":"ota"}""") }
        val link = link()
        val failure = failureOf { link.begin() }
        assertEquals(LinkFailure.REFUSED, failure.failure)
        assertEquals("ota", failure.detail)
        assertFalse(link.isMapping)
    }

    @Test
    fun `a begin answered with nonsense is a protocol error`() = linkTest {
        unit.onMessage = { ws, _ -> ws.send("""{"type":"map","op":"begin","ok":true,"leds":0,"maxLevel":100,"showMs":1,"timeoutMs":15000}""") }
        assertEquals(LinkFailure.PROTOCOL, failureOf { link().begin() }.failure)
    }

    @Test
    fun `a web server without the WebSocket is not a unit`() = linkTest {
        unit.acceptWebSocket = false
        assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link().begin() }.failure)
    }

    // ---- frame ----

    @Test
    fun `frame sends the mask in base64 and returns the time the acknowledgement arrived`() = linkTest {
        val clock = SteppingClock()
        val link = link(clock)
        link.begin()
        assertEquals("begin", unit.nextMessage().op)
        // the unit broadcasts its state to every client between the answers, and answers of other commands may be late
        unit.onMessage = { ws, message ->
            ws.send(FakeUnit.STATE)
            ws.send(FakeUnit.frameAck(message.seq + 1000))
            ws.send(FakeUnit.STATE)
            ws.send(FakeUnit.frameAck(message.seq))
            ws.send(FakeUnit.STATE)
        }
        val mask = ByteArray(25) { (it * 37 + 1).toByte() }
        val readingsBefore = clock.readings.size
        val caller = Thread.currentThread().name

        val ackNs = link.frame(mask, 8)

        val sent = unit.nextMessage()
        assertEquals("map", sent.getValue("cmd").jsonPrimitive.content)
        assertEquals("frame", sent.op)
        assertEquals(8, sent.getValue("level").jsonPrimitive.int)
        assertContentEquals(mask, Base64.getDecoder().decode(sent.getValue("mask").jsonPrimitive.content))
        assertTrue(sent.seq in 0..Int.MAX_VALUE)

        // one reading by the caller when the command went out, then one per message, taken on the reader thread of
        // the socket; the fourth message is the acknowledgement
        withTimeout(5000) { while (clock.readings.size < readingsBefore + 6) delay(5) }
        val readings = clock.readings.drop(readingsBefore)
        assertEquals(caller, readings[0].thread)
        val onArrival = readings.drop(1)
        assertTrue(onArrival.all { it.thread != caller }, "the clock was read after a hop to the caller")
        assertEquals(onArrival[3].ns, ackNs)
    }

    @Test
    fun `every frame has a fresh seq`() = linkTest {
        val link = link()
        link.begin()
        unit.nextMessage()
        val t1 = link.frame(byteArrayOf(1), 4)
        val t2 = link.frame(byteArrayOf(1), 4)
        assertTrue(t2 > t1)
        assertNotEquals(unit.nextMessage().seq, unit.nextMessage().seq)
    }

    @Test
    fun `a lost acknowledgement makes the command go out again with the same seq`() = linkTest {
        val link = link(ackTimeoutMs = 250)
        link.begin()
        unit.nextMessage()
        val frames = AtomicInteger()
        unit.onMessage = { ws, message ->
            // the first one is "lost"
            if (frames.incrementAndGet() >= 2) ws.send(FakeUnit.frameAck(message.seq))
        }
        link.frame(byteArrayOf(0x55, 0x01), 3)
        val first = unit.nextMessage()
        val second = unit.nextMessage()
        assertEquals(first, second)
        assertEquals(2, frames.get())
        // a repeated command says nothing about the round trip
        assertTrue(link.roundTripMs.isNaN())
    }

    @Test
    fun `a unit that never answers is a TIMEOUT after two resends`() = linkTest {
        val link = link(ackTimeoutMs = 150)
        link.begin()
        unit.nextMessage()
        unit.onMessage = { _, _ -> }
        val started = System.nanoTime()
        assertEquals(LinkFailure.TIMEOUT, failureOf { link.frame(byteArrayOf(1), 1) }.failure)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs >= 3 * 150, "gave up after $elapsedMs ms")
        val seqs = List(3) { unit.nextMessage().seq }
        assertEquals(1, seqs.toSet().size, "resends must repeat the seq: $seqs")
        assertNull(unit.received.poll(300, TimeUnit.MILLISECONDS), "a fourth attempt")

        // the link is still usable, and the next command is a new one
        unit.onMessage = unit::behave
        link.frame(byteArrayOf(1), 1)
        assertNotEquals(seqs[0], unit.nextMessage().seq)
    }

    @Test
    fun `a late acknowledgement of an abandoned frame is not taken for the next one`() = linkTest {
        val clock = SteppingClock()
        val link = link(clock, ackTimeoutMs = 100)
        link.begin()
        unit.nextMessage()
        unit.onMessage = { _, _ -> }
        failureOf { link.frame(byteArrayOf(1), 1) }
        val abandoned = unit.nextMessage().seq
        unit.received.clear()

        unit.onMessage = { ws, message ->
            ws.send(FakeUnit.frameAck(abandoned))
            Thread.sleep(50)
            ws.send(FakeUnit.frameAck(message.seq))
        }
        val before = clock.readings.size
        val ackNs = link.frame(byteArrayOf(2), 1)
        // readings: the send, the late acknowledgement, the right one
        assertEquals(clock.readings[before + 2].ns, ackNs)
    }

    @Test
    fun `error replies to a frame`() = linkTest {
        val link = link()
        link.begin()
        for ((error, expected) in listOf(
            "inactive" to LinkFailure.MAPPING_ENDED,
            "owner" to LinkFailure.MAPPING_ENDED,
            "mask" to LinkFailure.PROTOCOL,
        )) {
            unit.onMessage = { ws, message ->
                ws.send("""{"type":"map","op":"frame","seq":${message.seq},"ok":false,"error":"$error"}""")
            }
            val failure = failureOf { link.frame(byteArrayOf(1), 1) }
            assertEquals(expected, failure.failure, error)
            assertTrue(error in failure.detail, failure.detail)
        }
        assertFalse(link.isMapping)
    }

    @Test
    fun `a command the unit does not know is a protocol error`() = linkTest {
        val link = link()
        link.begin()
        unit.onMessage = { ws, _ -> ws.send("""{"type":"map","ok":false,"error":"op"}""") }
        assertEquals(LinkFailure.PROTOCOL, failureOf { link.hold() }.failure)
    }

    @Test
    fun `frame without a connection says that mapping has ended`() = linkTest {
        val failure = failureOf { link().frame(byteArrayOf(1), 1) }
        assertEquals(LinkFailure.MAPPING_ENDED, failure.failure)
    }

    @Test
    fun `roundTripMs is the median of the recent frame commands`() = linkTest {
        // every reading of the clock is 2 ms after the previous one: a command and its answer are 2 ms apart
        val link = link(SteppingClock(stepNs = 2_000_000))
        assertTrue(link.roundTripMs.isNaN())
        link.begin()
        assertTrue(link.roundTripMs.isNaN(), "only frame commands count")
        repeat(5) { link.frame(byteArrayOf(1), 1) }
        assertEquals(2.0, link.roundTripMs, 1e-9)

        // one slow answer among five does not move the median: a state message in front of it adds a reading
        unit.onMessage = { ws, message ->
            ws.send(FakeUnit.STATE)
            ws.send(FakeUnit.frameAck(message.seq))
        }
        link.frame(byteArrayOf(1), 1)
        assertEquals(2.0, link.roundTripMs, 1e-9)
    }

    // ---- hold and end ----

    @Test
    fun `hold keeps the mode alive`() = linkTest {
        val link = link()
        link.begin()
        unit.nextMessage()
        link.hold()
        assertEquals("""{"cmd":"map","op":"hold"}""", unit.nextMessage().toString())

        unit.onMessage = { ws, _ -> ws.send("""{"type":"map","op":"hold","ok":false,"error":"inactive"}""") }
        val failure = failureOf { link.hold() }
        assertEquals(LinkFailure.MAPPING_ENDED, failure.failure)
        assertEquals("inactive", failure.detail)
    }

    @Test
    fun `end leaves the mode without an event`() = linkTest {
        val link = link()
        link.begin()
        unit.nextMessage()
        val event = nextEvent(link)
        link.end()
        assertEquals("""{"cmd":"map","op":"end"}""", unit.nextMessage().toString())
        assertFalse(link.isMapping)
        assertTrue(link.isConnected)
        // "client" is the answer to our own command, not something the unit did on its own
        assertNull(withTimeoutOrNull(300) { event.await() })
        event.cancel()
    }

    @Test
    fun `end when not mapping does not wait for an answer`() = linkTest {
        val link = link()
        // not even connected: nothing to do
        link.end()
        assertEquals(0, unit.sockets.size)

        link.begin()
        link.end()
        unit.received.clear()
        unit.onMessage = { _, _ -> }
        val started = System.nanoTime()
        link.end()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 300)
        // sent all the same, in case this side is wrong about the unit
        assertEquals("end", unit.nextMessage().op)
    }

    // ---- what the unit and the network do on their own ----

    @Test
    fun `an unsolicited end is reported as an event`() = linkTest {
        val link = link()
        link.begin()
        val event = nextEvent(link)
        unit.sockets.last().send("""{"type":"map","op":"end","reason":"timeout"}""")
        assertEquals(LinkEvent.MappingEnded("timeout"), event.await())
        assertFalse(link.isMapping)
        assertTrue(link.isConnected)
    }

    @Test
    fun `an end in the middle of a command fails the command`() = linkTest {
        val link = link()
        link.begin()
        val event = nextEvent(link)
        // somebody picked an effect on the web page while a pattern was on its way
        unit.onMessage = { ws, _ ->
            ws.send(FakeUnit.STATE)
            ws.send("""{"type":"map","op":"end","reason":"player"}""")
        }
        val failure = failureOf { link.frame(byteArrayOf(1), 1) }
        assertEquals(LinkFailure.MAPPING_ENDED, failure.failure)
        assertEquals("player", failure.detail)
        assertEquals(LinkEvent.MappingEnded("player"), event.await())
    }

    @Test
    fun `a preempted owner can begin again`() = linkTest {
        val link = link()
        link.begin()
        val event = nextEvent(link)
        unit.sockets.last().send("""{"type":"map","op":"end","reason":"preempted"}""")
        assertEquals(LinkEvent.MappingEnded("preempted"), event.await())
        link.begin()
        assertTrue(link.isMapping)
        assertEquals(1, unit.sockets.size)
    }

    @Test
    fun `losing the socket in the middle of a command fails it and is reported`() = linkTest {
        val link = link(ackTimeoutMs = 5000)
        link.begin()
        unit.nextMessage()
        unit.onMessage = { _, _ -> }
        val event = nextEvent(link)
        val frame = async(Dispatchers.Default) { failureOf { link.frame(byteArrayOf(1), 1) } }
        // the command has reached the unit; now the unit browns out
        unit.nextMessage()
        unit.server.shutdown()

        assertEquals(LinkFailure.UNREACHABLE, frame.await().failure)
        assertEquals(LinkEvent.Disconnected, event.await())
        assertFalse(link.isConnected)
        assertFalse(link.isMapping)
        // the unit has left the mode with its owner
        assertEquals(LinkFailure.MAPPING_ENDED, failureOf { link.frame(byteArrayOf(1), 1) }.failure)
        assertEquals(LinkFailure.MAPPING_ENDED, failureOf { link.hold() }.failure)
        assertEquals(LinkFailure.UNREACHABLE, failureOf { link.begin() }.failure)
    }

    @Test
    fun `a connection closed by the unit is reported and begin connects anew`() = linkTest {
        val link = link(ackTimeoutMs = 5000)
        link.begin()
        unit.nextMessage()
        unit.onMessage = { _, _ -> }
        val event = nextEvent(link)
        val hold = async(Dispatchers.Default) { failureOf { link.hold() } }
        unit.nextMessage()
        unit.sockets.last().close(1001, "restarting")

        assertEquals(LinkFailure.UNREACHABLE, hold.await().failure)
        assertEquals(LinkEvent.Disconnected, event.await())
        assertFalse(link.isConnected)

        unit.onMessage = unit::behave
        link.begin()
        assertEquals(2, unit.sockets.size)
        link.frame(byteArrayOf(1), 1)
    }

    // ---- the map file ----

    @Test
    fun `uploadMap posts the file as the only part of a form`() = linkTest {
        unit.onRequest = { json("""{"ok":true,"count":2}""") }
        // line breaks and dashes in the data must not confuse anything
        val lmap = "LMAP".toByteArray() + ByteArray(40) { (it * 7).toByte() } + "\r\n--\r\n".toByteArray()
        link().uploadMap(lmap)

        val request = unit.nextRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/ledmap", request.path)
        val contentType = request.getHeader("Content-Type") ?: ""
        assertTrue(contentType.startsWith("multipart/form-data; boundary="), contentType)
        // unquoted, as the parsers of the ESP web servers take it: all after '=' (a browser-like "----..." prefix)
        val boundary = contentType.substringAfter("boundary=")
        assertTrue(boundary.matches(Regex("[A-Za-z0-9-]{16,70}")), boundary)
        assertEquals(contentType, "multipart/form-data; boundary=$boundary")
        val body = request.body.readByteArray()
        assertEquals(body.size.toString(), request.getHeader("Content-Length"), "the servers of the unit do not read chunked bodies")
        assertNull(request.getHeader("Transfer-Encoding"))

        // The bytes on the wire, exactly: the boundary, Content-Disposition, Content-Type, the empty line, the file,
        // the closing boundary. No Content-Length line in the part: the parsers of both ESP web servers would take
        // it for the empty line and hand over the file with a CR LF in front of it.
        val wire = ("--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"map\"; filename=\"ledmap.bin\"\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "\r\n").toByteArray(Charsets.US_ASCII) +
            lmap +
            "\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII)
        assertContentEquals(wire, body, String(body, Charsets.ISO_8859_1).take(300))

        // and what the web server of the unit makes of it
        val upload = assertNotNull(EspFormParser.parse(contentType, body))
        assertEquals("map", upload.name)
        assertEquals("ledmap.bin", upload.filename)
        assertContentEquals(lmap, upload.data)
    }

    @Test
    fun `a map full of line breaks and boundary look-alikes arrives intact`() = linkTest {
        unit.onRequest = { json("""{"ok":true,"count":1}""") }
        val link = link()
        val tricky = listOf(
            ByteArray(0),
            "\r\n".toByteArray(),
            "\r\n--LianaMapper".toByteArray(),
            "\r\r\n--\r\n--LianaMappe\r\n--".toByteArray(),
            ByteArray(600) { (it % 256).toByte() },
            ByteArray(16 + 8 * 1024) { (it * 131 + 7).toByte() },
        )
        for (lmap in tricky) {
            link.uploadMap(lmap)
            val request = unit.nextRequest()
            val upload = assertNotNull(EspFormParser.parse(request.getHeader("Content-Type") ?: "", request.body.readByteArray()))
            assertContentEquals(lmap, upload.data)
        }
    }

    @Test
    fun `the multipart body OkHttp builds itself would not survive the parser of the unit`() {
        // Why uploadMap writes the body by hand: okhttp3.MultipartBody adds a Content-Length line to the part, the
        // parser takes that line for the empty one, and the file arrives with a line break in front of it.
        val lmap = "LMAP".toByteArray() + ByteArray(20) { it.toByte() }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("map", "ledmap.bin", lmap.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        val bytes = okio.Buffer().also { body.writeTo(it) }.readByteArray()
        val upload = assertNotNull(EspFormParser.parse(body.contentType().toString(), bytes))
        assertContentEquals("\r\n".toByteArray() + lmap, upload.data)
    }

    @Test
    fun `uploadMap failures`() = linkTest {
        val link = link()
        // the answers of webOnLedmapPost() in src/web.cpp
        unit.onRequest = { json("""{"error":"space"}""", code = 507) }
        val noRoom = failureOf { link.uploadMap(ByteArray(24)) }
        assertEquals(LinkFailure.NO_ROOM, noRoom.failure)
        assertEquals(OkHttpMapperLink.HTTP_NO_ROOM, noRoom.httpStatus)
        assertEquals(MapperError.UNIT_NO_ROOM, errorOf(noRoom))

        unit.onRequest = { json("""{"error":"format"}""", code = 400) }
        val format = failureOf { link.uploadMap(ByteArray(24)) }
        assertEquals(LinkFailure.PROTOCOL, format.failure)
        assertEquals("HTTP 400 format", format.detail)
        assertEquals(OkHttpMapperLink.HTTP_MAP_REJECTED, format.httpStatus)
        assertEquals("format", (format.cause as UnitHttpStatus).error)
        assertEquals(MapperError.UNIT_REJECTED_FILE, errorOf(format))

        unit.onRequest = { json("""{"error":"size"}""", code = 413) }
        val size = failureOf { link.uploadMap(ByteArray(24)) }
        assertEquals(LinkFailure.PROTOCOL, size.failure)
        assertEquals(OkHttpMapperLink.HTTP_MAP_TOO_LONG, size.httpStatus)
        assertEquals(MapperError.UNIT_REJECTED_FILE, errorOf(size))

        // a status without the JSON of the unit
        unit.onRequest = { MockResponse().setResponseCode(500).setBody("oops") }
        val other = failureOf { link.uploadMap(ByteArray(24)) }
        assertEquals("HTTP 500", other.detail)
        assertEquals(500, other.httpStatus)
        assertEquals(MapperError.UNIT_PROTOCOL, errorOf(other))

        // firmware without the map API
        unit.onRequest = { MockResponse().setResponseCode(302).setBody("<html></html>") }
        val old = failureOf { link.uploadMap(ByteArray(24)) }
        assertEquals(LinkFailure.NOT_A_UNIT, old.failure)
        assertEquals(MapperError.NOT_A_UNIT, errorOf(old))
    }

    @Test
    fun `downloadMap returns the file or null`() = linkTest {
        val link = link()
        val lmap = ByteArray(16 + 8 * 3) { (255 - it).toByte() }
        unit.onRequest = {
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(okio.Buffer().write(lmap))
        }
        assertContentEquals(lmap, link.downloadMap())
        val request = unit.nextRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/ledmap", request.path)

        unit.onRequest = { json("""{"error":"nomap"}""", code = 404) }
        assertNull(link.downloadMap())

        unit.onRequest = { json("""{"error":"x"}""", code = 500) }
        assertEquals(LinkFailure.PROTOCOL, failureOf { link.downloadMap() }.failure)
    }

    @Test
    fun `deleteMap sends DELETE`() = linkTest {
        val link = link()
        unit.onRequest = { json("""{"ok":true}""") }
        link.deleteMap()
        val request = unit.nextRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/ledmap", request.path)

        unit.onRequest = { MockResponse().setResponseCode(302).setBody("<html></html>") }
        assertEquals(LinkFailure.NOT_A_UNIT, failureOf { link.deleteMap() }.failure)
    }

    // ---- close ----

    @Test
    fun `close ends the mapping mode and may be repeated`() = linkTest {
        val link = link()
        link.begin()
        unit.nextMessage()
        val event = nextEvent(link)
        link.close()
        link.close()
        assertEquals("end", unit.nextMessage().op)
        assertFalse(link.isConnected)
        assertFalse(link.isMapping)
        for (call in listOf<suspend () -> Unit>({ link.info() }, { link.begin() }, { link.frame(byteArrayOf(1), 1) }, { link.hold() })) {
            assertEquals(LinkFailure.UNREACHABLE, failureOf(call).failure)
        }
        // end after close is harmless, and closing is not a loss of the connection
        link.end()
        assertNull(withTimeoutOrNull(300) { event.await() })
        event.cancel()
    }

    @Test
    fun `a close that comes while the socket is being made does not leave it open`() = linkTest {
        // close() runs between the start of the connection and the creation of its socket: here from inside
        // the client provider, in the app from another thread at the same moment
        lateinit var link: OkHttpMapperLink
        var calls = 0
        link = OkHttpMapperLink(
            clients = {
                if (++calls == 1) link.close()
                unit.client
            },
            host = FakeUnit.HOST, clock = { System.nanoTime() },
            httpPort = unit.server.port, wsPort = unit.server.port, options = FakeUnit.options(),
        ).also { links += it }
        assertEquals(LinkFailure.UNREACHABLE, failureOf { link.begin() }.failure)
        assertFalse(link.isConnected)
        // long enough for a socket that was left alone to have been opened at the unit
        delay(500)
        withTimeoutOrNull(3000) { while (unit.goneSockets.size < unit.sockets.size) delay(10) }
        assertEquals(unit.sockets.size, unit.goneSockets.size, "a WebSocket nobody owns is still open at the unit")
    }

    @Test
    fun `messages that are not answers are ignored`() = linkTest {
        val link = link()
        link.begin()
        unit.nextMessage()
        unit.onMessage = { ws, message ->
            ws.send("not json")
            ws.send("[1,2]")
            ws.send("""{"type":"map","op":"frame","seq":"${message.seq}","ok":true}""")
            ws.send("""{"type":"map","op":"hold","ok":true}""")
            ws.send("""{"type":"state","op":"frame","seq":${message.seq},"ok":false,"error":"mask"}""")
            ws.send(FakeUnit.frameAck(message.seq))
        }
        link.frame(byteArrayOf(1), 1)
        assertTrue(link.isMapping)
    }

    @Test
    fun `close fails the command in flight`() = linkTest {
        val link = link(ackTimeoutMs = 5000)
        link.begin()
        unit.nextMessage()
        unit.onMessage = { _, _ -> }
        val frame = async(Dispatchers.Default) { failureOf { link.frame(byteArrayOf(1), 1) } }
        unit.nextMessage()
        link.close()
        assertEquals(LinkFailure.UNREACHABLE, frame.await().failure)
    }
}
