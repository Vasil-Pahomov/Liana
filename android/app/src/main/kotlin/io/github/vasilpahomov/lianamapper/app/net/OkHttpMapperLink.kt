package io.github.vasilpahomov.lianamapper.app.net

import io.github.vasilpahomov.lianamapper.base.rig.DeviceInfo
import io.github.vasilpahomov.lianamapper.base.rig.LinkEvent
import io.github.vasilpahomov.lianamapper.base.rig.LinkFailure
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperLink
import io.github.vasilpahomov.lianamapper.base.rig.MapperLinkException
import io.github.vasilpahomov.lianamapper.base.rig.MappingParams
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer

/**
 * One Liana unit on the local network (docs/mapping.md, section 2): HTTP for what the unit is and for its map
 * file, one WebSocket for the mapping mode.
 *
 * The unit is addressed by an IPv4 literal on purpose. The clients come bound to the Wi-Fi network through its
 * socket factory ([WifiBinding]), and that binds sockets only: a host name would still be resolved on the default
 * network, which is the mobile one while the phone sits on the unit's own access point.
 *
 * The unit runs everything in one loop and answers one HTTP client at a time, so every function here waits for
 * the previous one (a mutex). The WebSocket also carries the {"type":"state"} broadcasts meant for the web page;
 * answers are picked out by "type", "op" and, for frames, "seq".
 *
 * @param clients the client to use for the next connection; asked again every time, so that a link outlives a
 *   Wi-Fi reconnect (the client is bound to a network that is gone then)
 * @param host IPv4 literal of the unit
 * @param clock the clock of the rig: acknowledgement times are read from it
 * @param wsPort where the WebSocket is until [info] has said otherwise
 */
class OkHttpMapperLink(
    private val clients: () -> OkHttpClient,
    val host: String,
    private val clock: MapperClock,
    val httpPort: Int = DEFAULT_HTTP_PORT,
    wsPort: Int = DEFAULT_WS_PORT,
    private val options: Options = Options(),
) : MapperLink {

    constructor(
        client: OkHttpClient,
        host: String,
        clock: MapperClock,
        httpPort: Int = DEFAULT_HTTP_PORT,
        wsPort: Int = DEFAULT_WS_PORT,
        options: Options = Options(),
    ) : this({ client }, host, clock, httpPort, wsPort, options)

    data class Options(
        /**
         * How long an answer to a WebSocket command may take. Not shorter than 3 s: a state broadcast to a web
         * client that has silently gone can hold the unit up for 2 s.
         */
        val ackTimeoutMs: Long = 3000L,
        /** how many times a command without an answer is sent again before TIMEOUT */
        val resends: Int = 2,
        /** opening a TCP connection, and the whole opening of the WebSocket */
        val connectTimeoutMs: Long = 4000L,
        /** reading or writing an HTTP exchange */
        val httpTimeoutMs: Long = 8000L,
        /**
         * WebSocket pings of our own, 0 for none: a connection whose other end has vanished is noticed after one
         * to two intervals even when no command is in flight. Longer than the 10 s the unit can be stuck for.
         */
        val pingIntervalMs: Long = 15000L,
        /** frame commands the median round trip is taken over */
        val roundTripWindow: Int = 15,
    ) {
        init {
            require(ackTimeoutMs > 0 && resends >= 0 && connectTimeoutMs > 0 && httpTimeoutMs > 0)
            require(pingIntervalMs >= 0 && roundTripWindow >= 1)
        }
    }

    init {
        require(isIpv4Literal(host)) { "the unit is addressed by an IPv4 literal, not \"$host\"" }
        require(httpPort in 1..65535 && wsPort in 1..65535) { "ports $httpPort, $wsPort" }
    }

    /** The port the WebSocket is opened on: the one given, replaced by "ws" of /api/info once [info] was called. */
    @Volatile
    var wsPort: Int = wsPort
        private set

    private val mutex = Mutex()
    private val lock = Any()
    private val eventFlow = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // ---- guarded by lock ----
    private var closed = false
    private var connection: Connection? = null
    private var pending: Pending? = null

    /** the unit is in the mapping mode and this link owns it, as far as the messages seen so far tell */
    private var mapping = false
    private var nextSeq = Random.nextInt(0, 1 shl 20)
    private val roundTrips = ArrayDeque<Double>()
    private var derivedFrom: OkHttpClient? = null
    private var derived: OkHttpClient? = null

    override val events: Flow<LinkEvent> = eventFlow.asSharedFlow()

    @Volatile
    override var roundTripMs: Double = Double.NaN
        private set

    /** True while the WebSocket to the unit is open. */
    val isConnected: Boolean
        get() = synchronized(lock) { connection?.open == true }

    /** True while this link owns the mapping mode of the unit, as far as the messages seen so far tell. */
    val isMapping: Boolean
        get() = synchronized(lock) { mapping }

    // ---- MapperLink ----

    override suspend fun info(): DeviceInfo = mutex.withLock {
        val reply = http(Request.Builder().url(url(PATH_INFO)).get())
        // Old firmware answers every URL it does not know with 302 and its HTML page, and so may anything else
        // that listens on port 80.
        if (reply.code != 200) throw MapperLinkException(LinkFailure.NOT_A_UNIT, "HTTP ${reply.code}")
        val json = reply.json() ?: throw MapperLinkException(LinkFailure.NOT_A_UNIT, "no JSON")
        if (json.string("device") != DEVICE_ID) throw MapperLinkException(LinkFailure.NOT_A_UNIT, "device")
        val api = json.int("api") ?: 0
        if (api < MIN_API) throw MapperLinkException(LinkFailure.NOT_A_UNIT, "api $api")
        val leds = json.int("leds") ?: throw MapperLinkException(LinkFailure.PROTOCOL, "info: leds")
        json.int("ws")?.takeIf { it in 1..65535 }?.let { wsPort = it }
        val map = json["map"] as? JsonObject
        DeviceInfo(
            name = json.string("name").orEmpty().ifEmpty { host },
            ledCount = leds,
            api = api,
            firmware = json.string("fw").orEmpty(),
            mapPresent = map?.boolean("present") ?: false,
            mapCount = map?.int("count") ?: 0,
            mapMaxCount = map?.int("maxCount") ?: 0,
        )
    }

    override suspend fun begin(): MappingParams = mutex.withLock {
        connect()
        val reply = exchange("begin", whenGone = LinkFailure.UNREACHABLE).reply.msg
        when (reply.boolean("ok")) {
            true -> {
                val leds = reply.int("leds")
                val maxLevel = reply.int("maxLevel")
                val showMs = reply.int("showMs")
                val timeoutMs = reply.int("timeoutMs")
                if (leds == null || leds < 1 || maxLevel == null || maxLevel !in 1..255 ||
                    showMs == null || showMs < 0 || timeoutMs == null || timeoutMs < 1
                ) {
                    throw MapperLinkException(LinkFailure.PROTOCOL, "begin: $reply")
                }
                MappingParams(ledCount = leds, maxLevel = maxLevel, showMs = showMs, timeoutMs = timeoutMs)
            }
            false -> throw MapperLinkException(LinkFailure.REFUSED, reply.string("error").orEmpty())
            null -> throw MapperLinkException(LinkFailure.PROTOCOL, "begin: $reply")
        }
    }

    override suspend fun frame(mask: ByteArray, level: Int): Long = mutex.withLock {
        // A fresh number for every call and the same one for its resends: the acknowledgement of an earlier
        // frame that arrives late can then never be taken for this one.
        val seq = synchronized(lock) {
            val s = nextSeq
            nextSeq = if (s == Int.MAX_VALUE) 0 else s + 1
            s
        }
        val done = exchange("frame", seq) {
            put("seq", seq)
            put("level", level.coerceIn(0, 255))
            put("mask", Base64.getEncoder().encodeToString(mask))
        }
        val reply = done.reply.msg
        when (reply.boolean("ok")) {
            true -> {
                // a resent command took at least one timeout: that is not what a round trip takes
                if (done.sends == 1) recordRoundTrip((done.reply.arrivedNs - done.sentNs) / 1e6)
                done.reply.arrivedNs
            }
            false -> throw commandError("frame", reply)
            null -> throw MapperLinkException(LinkFailure.PROTOCOL, "frame: $reply")
        }
    }

    override suspend fun hold(): Unit = mutex.withLock {
        val reply = exchange("hold").reply.msg
        when (reply.boolean("ok")) {
            true -> Unit
            false -> throw commandError("hold", reply)
            null -> throw MapperLinkException(LinkFailure.PROTOCOL, "hold: $reply")
        }
    }

    override suspend fun end(): Unit = mutex.withLock {
        val (socket, wasMapping) = synchronized(lock) {
            // Without a connection there is nothing to leave: the unit ends the mode of an owner that is gone.
            val conn = connection
            if (closed || conn == null || !conn.open) return@withLock
            val was = mapping
            // from here on an "end" message is the answer to this command, not news
            mapping = false
            conn.socket to was
        }
        if (!wasMapping) {
            // As far as the messages tell there is no mode to leave. Said all the same, in case this side missed
            // something, but without waiting: the answer may be a refusal, or nothing at all from a busy unit.
            socket?.send(END_COMMAND)
            return@withLock
        }
        try {
            // Whatever comes back is fine: "end" with its reason, or the error of a mode that was not on.
            exchange("end")
        } catch (e: MapperLinkException) {
            // a connection that broke meanwhile has ended the mode as well
            if (e.failure != LinkFailure.MAPPING_ENDED && e.failure != LinkFailure.UNREACHABLE) throw e
        }
    }

    override suspend fun uploadMap(lmap: ByteArray): Unit = mutex.withLock {
        val boundary = multipartBoundary(lmap)
        val body = multipartMapBody(lmap, boundary).toRequestBody("multipart/form-data; boundary=$boundary".toMediaType())
        val reply = http(Request.Builder().url(url(PATH_LEDMAP)).post(body))
        when (reply.code) {
            200 -> Unit
            HTTP_NO_ROOM -> throw MapperLinkException(LinkFailure.NO_ROOM, reply.error(), reply.status())
            // HTTP_MAP_REJECTED, HTTP_MAP_TOO_LONG and the rest: PROTOCOL with the status as the cause
            else -> throw httpError(reply)
        }
    }

    override suspend fun downloadMap(): ByteArray? = mutex.withLock {
        val reply = http(Request.Builder().url(url(PATH_LEDMAP)).get())
        when (reply.code) {
            200 -> if (reply.truncated) throw MapperLinkException(LinkFailure.PROTOCOL, "map too long") else reply.body
            404 -> null
            else -> throw httpError(reply)
        }
    }

    override suspend fun deleteMap(): Unit = mutex.withLock {
        val reply = http(Request.Builder().url(url(PATH_LEDMAP)).delete())
        if (reply.code != 200) throw httpError(reply)
    }

    override fun close() {
        var conn: Connection? = null
        var waiting: Pending? = null
        var wasOpen = false
        var sayEnd = false
        synchronized(lock) {
            if (closed) return
            closed = true
            conn = connection
            connection = null
            wasOpen = conn?.open == true
            waiting = pending
            pending = null
            // also when a "begin" may still be on its way: the unit must not be left in the mode
            sayEnd = mapping || waiting != null
            mapping = false
        }
        waiting?.reply?.completeExceptionally(closedError())
        val c = conn ?: return
        c.opened.completeExceptionally(closedError())
        val socket = c.socket ?: return
        if (wasOpen) {
            // Queued messages go out before the close frame; a unit that misses both ends the mode all the same
            // when the connection of the owner goes.
            if (sayEnd) socket.send(END_COMMAND)
            socket.close(CLOSE_NORMAL, null)
        } else {
            socket.cancel()
        }
    }

    // ---- WebSocket ----

    private class Reply(val arrivedNs: Long, val msg: JsonObject)

    private class Pending(val op: String, val seq: Int?) {
        val reply = CompletableDeferred<Reply>()
    }

    private class Exchange(val reply: Reply, val sentNs: Long, val sends: Int)

    private inner class Connection : WebSocketListener() {
        val opened = CompletableDeferred<Unit>()

        @Volatile
        var socket: WebSocket? = null

        /** guarded by lock */
        var open = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            // connect() sets it too, but this may run before newWebSocket() has returned there
            socket = webSocket
            synchronized(lock) { if (connection === this) open = true }
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // First of all, on the reader thread: any hop from here would add its delay to the time of the
            // acknowledgement, and the choice of the camera frame hangs on that time.
            val arrivedNs = clock.nowNs()
            onText(this, text, arrivedNs)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(CLOSE_NORMAL, null)
            lost(this, null, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(this, null, null)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(this, t, response)
    }

    /** Opens the WebSocket unless it is open. */
    private suspend fun connect() {
        val conn = Connection()
        synchronized(lock) {
            if (closed) throw closedError()
            val current = connection
            if (current != null && current.open) return
            // an attempt that was given up while it was still connecting
            current?.socket?.cancel()
            connection = conn
        }
        val url = HttpUrl.Builder().scheme("http").host(host).port(wsPort).build()
        val opened = try {
            conn.socket = client().newWebSocket(Request.Builder().url(url).build(), conn)
            // await() throws what lost() made of a failed connection, and what close() made of one it found
            // still without a socket to cancel: either way the socket must not be left to open on its own
            withTimeoutOrNull(options.connectTimeoutMs) { conn.opened.await() }
        } catch (e: Throwable) {
            abandon(conn)
            throw e
        }
        if (opened == null) {
            abandon(conn)
            throw MapperLinkException(LinkFailure.UNREACHABLE, "no answer")
        }
    }

    private fun abandon(conn: Connection) {
        synchronized(lock) { if (connection === conn) connection = null }
        conn.socket?.cancel()
    }

    /**
     * Sends one command and waits for its answer, sending it again when none comes: commands are idempotent, the
     * unit just carries a repeated one out again.
     *
     * @param whenGone what a missing connection is called: for a mapping command it means the mode is over
     */
    private suspend fun exchange(
        op: String,
        seq: Int? = null,
        whenGone: LinkFailure = LinkFailure.MAPPING_ENDED,
        fields: JsonObjectBuilder.() -> Unit = {},
    ): Exchange {
        val text = buildJsonObject {
            put("cmd", "map")
            put("op", op)
            fields()
        }.toString()
        val waiting = Pending(op, seq)
        val socket = synchronized(lock) {
            if (closed) throw closedError()
            val conn = connection?.takeIf { it.open }
                ?: throw MapperLinkException(whenGone, if (whenGone == LinkFailure.MAPPING_ENDED) "disconnected" else "connection lost")
            pending = waiting
            conn.socket
        }
        try {
            var sentNs = 0L
            for (send in 1..1 + options.resends) {
                sentNs = clock.nowNs()
                if (socket == null || !socket.send(text)) throw MapperLinkException(LinkFailure.UNREACHABLE, "connection lost")
                val reply = withTimeoutOrNull(options.ackTimeoutMs) { waiting.reply.await() }
                    // the answer and the timeout came together: asking again would find nobody waiting for it
                    ?: if (waiting.reply.isCompleted) waiting.reply.await() else null
                if (reply != null) return Exchange(reply, sentNs, send)
            }
            throw MapperLinkException(LinkFailure.TIMEOUT, "$op: no answer")
        } finally {
            synchronized(lock) { if (pending === waiting) pending = null }
        }
    }

    /** Runs on the reader thread of the socket. */
    private fun onText(conn: Connection, text: String, arrivedNs: Long) {
        val msg = parseObject(text) ?: return
        if (msg.string("type") != "map") return
        val op = msg.string("op")
        val ok = msg.boolean("ok")
        val error = msg.string("error").orEmpty()
        var event: LinkEvent? = null
        var deliver: (() -> Unit)? = null
        synchronized(lock) {
            if (connection !== conn) return
            val waiting = pending
            when {
                // {"type":"map","op":"end","reason":...}: the mode is over, asked for or not
                op == "end" && ok == null -> {
                    val reason = msg.string("reason").orEmpty()
                    val wasOn = mapping
                    mapping = false
                    if (waiting != null && waiting.op == "end") {
                        pending = null
                        deliver = { waiting.reply.complete(Reply(arrivedNs, msg)) }
                    } else {
                        if (waiting != null && waiting.op != "begin") {
                            // the command in flight will be answered "inactive"; the reason is the better news
                            pending = null
                            deliver = { waiting.reply.completeExceptionally(MapperLinkException(LinkFailure.MAPPING_ENDED, reason)) }
                        }
                        if (wasOn) event = LinkEvent.MappingEnded(reason)
                    }
                }
                waiting == null -> Unit
                // {"type":"map","ok":false,"error":"op"}: the unit does not know the command
                op == null -> {
                    pending = null
                    deliver = { waiting.reply.completeExceptionally(MapperLinkException(LinkFailure.PROTOCOL, "${waiting.op}: $error")) }
                }
                op != waiting.op -> Unit
                // the acknowledgement of an earlier frame
                waiting.seq != null && msg.int("seq") != waiting.seq -> Unit
                else -> {
                    // The state follows the messages in the order they came, here and nowhere else: an "end"
                    // right behind this answer must find the mode on.
                    if (op == "begin" && ok == true) mapping = true
                    if (ok == false && (error == "inactive" || error == "owner")) mapping = false
                    pending = null
                    deliver = { waiting.reply.complete(Reply(arrivedNs, msg)) }
                }
            }
        }
        deliver?.invoke()
        event?.let { eventFlow.tryEmit(it) }
    }

    /** The socket is gone: closed by the unit, failed, or never opened. Runs on a thread of the client. */
    private fun lost(conn: Connection, cause: Throwable?, response: Response?) {
        var wasOpen = false
        var waiting: Pending? = null
        synchronized(lock) {
            if (connection !== conn) return
            connection = null
            wasOpen = conn.open
            conn.open = false
            waiting = pending
            pending = null
            mapping = false
        }
        if (!wasOpen) {
            // An HTTP answer that is not the upgrade: something listens there, but not the WebSocket of a unit.
            val failure = if (response != null) LinkFailure.NOT_A_UNIT else LinkFailure.UNREACHABLE
            val detail = if (response != null) "HTTP ${response.code}" else cause?.message ?: "no connection"
            conn.opened.completeExceptionally(MapperLinkException(failure, detail, cause))
            return
        }
        waiting?.reply?.completeExceptionally(MapperLinkException(LinkFailure.UNREACHABLE, "connection lost", cause))
        eventFlow.tryEmit(LinkEvent.Disconnected)
    }

    private fun commandError(op: String, reply: JsonObject): MapperLinkException {
        val error = reply.string("error").orEmpty()
        return if (error == "inactive" || error == "owner") {
            MapperLinkException(LinkFailure.MAPPING_ENDED, error)
        } else {
            MapperLinkException(LinkFailure.PROTOCOL, "$op: $error")
        }
    }

    private fun recordRoundTrip(ms: Double) = synchronized(lock) {
        roundTrips.addLast(ms)
        while (roundTrips.size > options.roundTripWindow) roundTrips.removeFirst()
        val sorted = roundTrips.sorted()
        val mid = sorted.size / 2
        roundTripMs = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    // ---- HTTP ----

    private class HttpReply(val code: Int, val body: ByteArray, val truncated: Boolean) {
        fun json(): JsonObject? = if (truncated) null else parseObject(body.toString(Charsets.UTF_8))

        /** "error" of the JSON the unit sends with a failure, empty when there is none */
        fun error(): String = json()?.string("error").orEmpty()

        /** the cause of a [MapperLinkException] made of this answer, see [httpStatus] */
        fun status() = UnitHttpStatus(code, error())
    }

    private suspend fun http(request: Request.Builder): HttpReply {
        if (synchronized(lock) { closed }) throw closedError()
        // The web server of the unit serves one client at a time: a connection kept open for reuse would stand
        // in the way of the web page.
        val call = client().newCall(request.header("Connection", "close").build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(MapperLinkException(LinkFailure.UNREACHABLE, e.message ?: e.javaClass.simpleName, e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use { r ->
                            val body = r.body
                            if (body == null) HttpReply(r.code, ByteArray(0), false) else readLimited(r.code, body)
                        }
                    } catch (e: IOException) {
                        cont.resumeWithException(MapperLinkException(LinkFailure.UNREACHABLE, e.message ?: e.javaClass.simpleName, e))
                        return
                    }
                    cont.resume(reply)
                }
            })
        }
    }

    /** Nothing a unit sends is long; whatever else answers on the address must not fill the memory. */
    private fun readLimited(code: Int, body: ResponseBody): HttpReply {
        val source = body.source()
        val buffer = Buffer()
        while (buffer.size <= MAX_BODY_BYTES) {
            if (source.read(buffer, 8192L) == -1L) return HttpReply(code, buffer.readByteArray(), false)
        }
        return HttpReply(code, buffer.readByteArray(MAX_BODY_BYTES), true)
    }

    private fun httpError(reply: HttpReply): MapperLinkException {
        val status = reply.status()
        // a redirect is how firmware without the mapping API answers a URL it does not know
        val failure = if (reply.code in 300..399) LinkFailure.NOT_A_UNIT else LinkFailure.PROTOCOL
        return MapperLinkException(failure, status.message.orEmpty(), status)
    }

    private fun url(path: String): HttpUrl =
        HttpUrl.Builder().scheme("http").host(host).port(httpPort).encodedPath(path).build()

    /**
     * The client of the moment with what this link needs of it. Redirects are not followed: a unit never
     * redirects an API call, and a captive portal or an old firmware must be seen as what it is.
     */
    private fun client(): OkHttpClient {
        val base = clients()
        synchronized(lock) {
            val ready = derived
            if (ready != null && derivedFrom === base) return ready
            val built = base.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(options.connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(options.httpTimeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(options.httpTimeoutMs, TimeUnit.MILLISECONDS)
                .pingInterval(options.pingIntervalMs, TimeUnit.MILLISECONDS)
                .build()
            derivedFrom = base
            derived = built
            return built
        }
    }

    private fun closedError() = MapperLinkException(LinkFailure.UNREACHABLE, "closed")

    companion object {
        const val DEFAULT_HTTP_PORT = 80
        const val DEFAULT_WS_PORT = 81

        /** the address of a unit that runs its own access point */
        const val ACCESS_POINT_ADDRESS = "192.168.4.1"

        // The statuses POST /api/ledmap fails with (docs/mapping.md 2.2, src/web.cpp webOnLedmapPost()); a failure
        // made of one carries it as [httpStatus].

        /** "format": not a map file (header, count above the unit's maximum, fewer bytes than the header says) */
        const val HTTP_MAP_REJECTED = 400

        /** "size": more bytes than the header of the file says */
        const val HTTP_MAP_TOO_LONG = 413

        /** "space": no room for the map on the unit's flash; reported as [LinkFailure.NO_ROOM] */
        const val HTTP_NO_ROOM = 507

        private const val DEVICE_ID = "liana"
        private const val MIN_API = 1
        private const val PATH_INFO = "/api/info"
        private const val PATH_LEDMAP = "/api/ledmap"
        private const val MAP_FIELD = "map"
        private const val MAP_FILE_NAME = "ledmap.bin"
        private const val END_COMMAND = "{\"cmd\":\"map\",\"op\":\"end\"}"
        private const val CLOSE_NORMAL = 1000
        private const val MAX_BODY_BYTES = 1L shl 20

        private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

        /** True for "192.168.4.1" and the like: what a unit can be addressed by. */
        fun isIpv4Literal(text: String): Boolean {
            val match = IPV4.matchEntire(text) ?: return false
            return match.groupValues.drop(1).all { it.toInt() <= 255 }
        }

        private fun parseObject(text: String): JsonObject? = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

        private fun JsonObject.boolean(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

        /** A boundary that does not occur in the file. */
        internal fun multipartBoundary(content: ByteArray): String {
            while (true) {
                val boundary = "----LianaMapper" + java.lang.Long.toHexString(Random.nextLong()).padStart(16, '0')
                if (indexOf(content, boundary.toByteArray(Charsets.US_ASCII)) < 0) return boundary
            }
        }

        /**
         * The body of POST /api/ledmap: a form with the one file field "map".
         *
         * Written out by hand, the way a browser does it. The web servers of both ESP cores know two headers of a
         * part, Content-Disposition and Content-Type, and take the next line for the empty one that ends them;
         * the multipart builder of OkHttp puts a Content-Length there, which would arrive as the first bytes of
         * the file.
         */
        internal fun multipartMapBody(lmap: ByteArray, boundary: String): ByteArray {
            val out = ByteArrayOutputStream(lmap.size + 256)
            val head = "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"$MAP_FIELD\"; filename=\"$MAP_FILE_NAME\"\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(lmap)
            out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII))
            return out.toByteArray()
        }

        private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
                return i
            }
            return -1
        }
    }
}

/**
 * An HTTP answer of the unit that [OkHttpMapperLink] reports as a failure: the cause of that [MapperLinkException].
 * [error] is the "error" of the unit's JSON, empty when there is none.
 */
class UnitHttpStatus(val code: Int, val error: String) : Exception(if (error.isEmpty()) "HTTP $code" else "HTTP $code $error")

/** The HTTP status of the unit's answer this failure was made of; null when it was not made of one. */
val MapperLinkException.httpStatus: Int?
    get() = (cause as? UnitHttpStatus)?.code
