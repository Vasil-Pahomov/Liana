package io.github.vasilpahomov.lianamapper.app.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Names of mapping sessions: the local date and time they were started at, which sorts and reads well. */
object SessionNames {
    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /** "2026-12-01 21:05:33" for the moment [epochMs] in [zone]. */
    fun of(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String = FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** [base], or "[base] (2)", "[base] (3)", ... : the first that is not in [taken]. */
    fun unique(base: String, taken: Collection<String>): String {
        if (base !in taken) return base
        var n = 2
        while ("$base ($n)" in taken) n++
        return "$base ($n)"
    }

    /**
     * A file name for an export: [parts] joined by "-", every character that a file system or a share target may
     * choke on replaced by "_", and [extension] appended.
     */
    fun exportFileName(parts: List<String>, extension: String): String {
        val stem = parts.filter { it.isNotBlank() }.joinToString("-") { part ->
            part.trim().map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_' || c == '.') c else '_' }.joinToString("")
        }.ifEmpty { "liana-map" }
        return "$stem.$extension"
    }
}
