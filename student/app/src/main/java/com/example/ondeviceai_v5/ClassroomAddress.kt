package com.example.ondeviceai_v5

/** Manual fallback for networks without multicast. Never resolve a hostname or URL. */
internal object ClassroomAddress {
    fun parse(input: String): Pair<String, Int>? {
        val parts = input.trim().split(':')
        if (parts.size != 2 || parts[1].length !in 1..5 || parts[1].any { it !in '0'..'9' }) return null
        val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val octets = parts[0].split('.')
        if (octets.size != 4) return null
        val bytes = octets.map { part ->
            if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
            part.toInt().takeIf { it in 0..255 } ?: return null
        }
        val local = bytes[0] == 10 || (bytes[0] == 172 && bytes[1] in 16..31) ||
            (bytes[0] == 192 && bytes[1] == 168)
        return if (local) bytes.joinToString(".") to port else null
    }
}
