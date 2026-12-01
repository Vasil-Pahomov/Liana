package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.app.net.OkHttpMapperLink

/** The address of a unit as the user types it. */
object UnitAddress {
    /** The longest text an IPv4 literal can be: "255.255.255.255". */
    const val MAX_LENGTH = 15

    /**
     * The canonical IPv4 literal ("192.168.4.1") for what was typed, null when it is not the address of a host:
     * not four numbers 0..255, or 0.x.x.x, 127.x.x.x, multicast, broadcast. Spaces around it are ignored and
     * leading zeros dropped ("192.168.004.001" is read as 192.168.4.1, not as octal).
     */
    fun parse(text: String): String? {
        val trimmed = text.trim()
        if (!OkHttpMapperLink.isIpv4Literal(trimmed)) return null
        val parts = trimmed.split('.').map { it.toInt() }
        val first = parts[0]
        if (first == 0 || first == 127 || first >= 224) return null
        return parts.joinToString(".")
    }

    fun isValid(text: String): Boolean = parse(text) != null

    /**
     * What an address field keeps of a keystroke: digits and dots only, a comma taken for a dot (the decimal
     * keyboard of a Russian or German locale has a comma where the dot should be), at most [MAX_LENGTH].
     */
    fun sanitizeInput(text: String): String =
        text.map { if (it == ',') '.' else it }.filter { it.isDigit() || it == '.' }.joinToString("").take(MAX_LENGTH)

    /**
     * True when [gateway] is the address of a unit that runs its own access point: the phone is then on the
     * unit's network and the unit is the gateway itself.
     */
    fun isUnitAccessPoint(gateway: String?): Boolean = gateway == OkHttpMapperLink.ACCESS_POINT_ADDRESS
}
