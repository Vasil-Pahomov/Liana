package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.app.data.SessionStore
import io.github.vasilpahomov.lianamapper.base.model.MapCodec
import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import java.io.IOException
import java.io.OutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** A stored session as the list of saved sessions shows it. */
data class SavedSession(
    val unit: String,
    val name: String,
    /** when it was last saved, milliseconds since the epoch */
    val modifiedAtMs: Long,
    /** when it was started; [modifiedAtMs] when the file does not say */
    val createdAtMs: Long,
    val ledCount: Int,
    val stations: Int,
    /** LEDs with a position in the stored model; null without a model */
    val placed: Int?,
    /** the stored model says the map is complete; null without a model */
    val complete: Boolean?,
    val sizeBytes: Long,
    /** false: the file is there but is not a session this app can read; it can only be deleted */
    val readable: Boolean,
)

/**
 * The sessions of [SessionStore] as the app uses them: saved as MapCodec JSON, listed with a summary read from
 * the files (kept in memory while the file is unchanged), loaded, exported. Blocking: call off the main thread.
 * Safe to use from several threads.
 */
class SessionLibrary(val store: SessionStore, private val codec: MapCodec) {

    private class Cached(val modifiedAtMs: Long, val sizeBytes: Long, val summary: SavedSession)

    private val cache = HashMap<Pair<String, String>, Cached>()

    @Throws(IOException::class)
    fun save(session: MappingSession) {
        store.saveSession(session.deviceName, session.name, codec.sessionToJson(session))
    }

    /** The session, null when there is none. @throws IllegalArgumentException when the file is not a session */
    @Throws(IOException::class)
    fun load(unit: String, name: String): MappingSession? = store.loadSession(unit, name)?.let(codec::sessionFromJson)

    /** The stored text of the session as it is, null when there is none. */
    @Throws(IOException::class)
    fun text(unit: String, name: String): String? = store.loadSession(unit, name)

    fun delete(unit: String, name: String): Boolean {
        synchronized(cache) { cache.remove(unit to name) }
        return store.deleteSession(unit, name)
    }

    /** Names of the sessions of [unit]. */
    fun names(unit: String): Set<String> = store.listSessions(unit).mapTo(HashSet()) { it.name }

    /** The stored sessions of [unit] (of every unit when null), the most recently saved first. */
    fun list(unit: String? = null): List<SavedSession> {
        val entries = store.listSessions(unit)
        val out = ArrayList<SavedSession>(entries.size)
        for (e in entries) {
            val key = e.unit to e.name
            val hit = synchronized(cache) { cache[key] }
            if (hit != null && hit.modifiedAtMs == e.modifiedAtMs && hit.sizeBytes == e.sizeBytes) {
                out += hit.summary
                continue
            }
            val text = try {
                store.loadSession(e.unit, e.name)
            } catch (x: IOException) {
                null
            } ?: continue
            val summary = summarize(e.unit, e.name, e.modifiedAtMs, e.sizeBytes, text)
            synchronized(cache) { cache[key] = Cached(e.modifiedAtMs, e.sizeBytes, summary) }
            out += summary
        }
        return out
    }

    /**
     * The most recent readable session of [unit] with stations of a garland of [ledCount] LEDs: the one to offer
     * to continue when the app connects to the unit.
     */
    fun latestToContinue(unit: String, ledCount: Int): SavedSession? =
        list(unit).firstOrNull { it.readable && it.ledCount == ledCount && it.stations > 0 }

    /** The diagnostic zip of a stored session (session.json, ledmap.bin, frame dumps); does not close [out]. */
    @Throws(IOException::class)
    fun exportZip(unit: String, name: String, out: OutputStream) = store.exportSession(unit, name, out)

    @Throws(IOException::class)
    fun saveMap(unit: String, lmap: ByteArray) = store.saveMap(unit, lmap)

    /** The copy of [unit]'s map the phone kept when it was last saved to the unit; null when there is none. */
    @Throws(IOException::class)
    fun loadMap(unit: String): ByteArray? = store.loadMap(unit)

    companion object {
        /**
         * What the list shows of a session file, read from the JSON tree without building the session: the
         * observations of a long session are many objects that the list has no use for.
         */
        fun summarize(unit: String, name: String, modifiedAtMs: Long, sizeBytes: Long, text: String): SavedSession {
            val unreadable = SavedSession(unit, name, modifiedAtMs, modifiedAtMs, 0, 0, null, null, sizeBytes, readable = false)
            val root = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (e: IllegalArgumentException) {
                null
            } ?: return unreadable
            val ledCount = root.int("ledCount") ?: return unreadable
            val stations = (root["stations"] as? JsonArray)?.size ?: return unreadable
            val model = root["reconstruction"] as? JsonObject
            val unknown = (model?.get("stats") as? JsonObject)?.int("unknown")
            val complete = ((model?.get("guidance") as? JsonObject)?.get("complete") as? JsonPrimitive)?.booleanOrNull
            return SavedSession(
                unit = unit,
                name = name,
                modifiedAtMs = modifiedAtMs,
                createdAtMs = (root["createdAtMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: modifiedAtMs,
                ledCount = ledCount,
                stations = stations,
                placed = if (model != null && unknown != null) ledCount - unknown else null,
                complete = if (model != null) complete else null,
                sizeBytes = sizeBytes,
                readable = true,
            )
        }

        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    }
}
