package io.github.vasilpahomov.lianamapper.app.net

import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/**
 * A scripted Liana unit on the loopback interface: HTTP and the WebSocket on one port (the real unit uses 80
 * and 81; the link takes both as parameters).
 */
class FakeUnit : AutoCloseable {
    val server = MockWebServer()
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** the WebSocket messages the unit has received, in order */
    val received = LinkedBlockingQueue<JsonObject>()

    /** the HTTP requests the unit has received (not the WebSocket upgrade) */
    val requests = LinkedBlockingQueue<RecordedRequest>()

    /** the unit's end of the WebSocket connections, in the order they were opened */
    val sockets = CopyOnWriteArrayList<WebSocket>()

    /** the connections of [sockets] that have been closed or broken since */
    val goneSockets = CopyOnWriteArrayList<WebSocket>()

    /** what the unit does with a WebSocket message; the default is a unit that works */
    @Volatile
    var onMessage: (WebSocket, JsonObject) -> Unit = ::behave

    /** what the unit answers to an HTTP request */
    @Volatile
    var onRequest: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404).setBody("""{"error":"nomap"}""") }

    /** false: the port answers HTTP only, as a web server that is not a unit */
    @Volatile
    var acceptWebSocket = true

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (acceptWebSocket && "websocket".equals(request.getHeader("Upgrade"), ignoreCase = true)) {
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            sockets += webSocket
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val message = Json.parseToJsonElement(text).jsonObject
                            received += message
                            onMessage(webSocket, message)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            goneSockets.addIfAbsent(webSocket)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            goneSockets.addIfAbsent(webSocket)
                        }
                    })
                }
                requests += request
                return onRequest(request)
            }
        }
        server.start(InetAddress.getByName(HOST), 0)
    }

    fun link(
        clock: MapperClock = MapperClock { System.nanoTime() },
        ackTimeoutMs: Long = 400,
        resends: Int = 2,
    ) = OkHttpMapperLink(
        client = client,
        host = HOST,
        clock = clock,
        httpPort = server.port,
        wsPort = server.port,
        options = options(ackTimeoutMs, resends),
    )

    companion object {
        const val HOST = "127.0.0.1"
        const val BEGIN_OK = """{"type":"map","op":"begin","ok":true,"leds":200,"maxLevel":100,"showMs":1,"timeoutMs":15000}"""
        const val STATE = """{"type":"state","anim":103,"mapping":true,"on":true}"""

        /** Short timeouts, so that a test of a lost answer takes a fraction of a second. */
        fun options(ackTimeoutMs: Long = 400, resends: Int = 2) =
            OkHttpMapperLink.Options(ackTimeoutMs = ackTimeoutMs, resends = resends, connectTimeoutMs = 3000)

        fun frameAck(seq: Int) = """{"type":"map","op":"frame","seq":$seq,"ok":true}"""

        val JsonObject.op: String? get() = this["op"]?.jsonPrimitive?.content
        val JsonObject.seq: Int get() = this.getValue("seq").jsonPrimitive.int
    }

    /** The next WebSocket message the unit received; fails when none comes. */
    fun nextMessage(): JsonObject =
        received.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("the unit received no message")

    fun nextRequest(): RecordedRequest =
        requests.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("the unit received no request")

    /** What a unit that works answers. */
    fun behave(webSocket: WebSocket, message: JsonObject) {
        when (message.op) {
            "begin" -> webSocket.send(BEGIN_OK)
            "frame" -> webSocket.send(frameAck(message.seq))
            "hold" -> webSocket.send("""{"type":"map","op":"hold","ok":true}""")
            "end" -> webSocket.send("""{"type":"map","op":"end","reason":"client"}""")
        }
    }

    override fun close() {
        try {
            server.shutdown()
        } catch (e: java.io.IOException) {
            // a connection that would not close in time; the test is over anyway
        }
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

/** A clock that advances by a fixed step every time it is read and remembers who read it. */
class SteppingClock(private val stepNs: Long = 1_000_000L) : MapperClock {
    class Reading(val ns: Long, val thread: String)

    private val now = AtomicLong(1_000_000_000L)
    val readings = CopyOnWriteArrayList<Reading>()

    override fun nowNs(): Long {
        val value = now.addAndGet(stepNs)
        readings += Reading(value, Thread.currentThread().name)
        return value
    }
}
