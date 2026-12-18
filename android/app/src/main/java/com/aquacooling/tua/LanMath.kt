package com.aquacooling.tua

object LanMath {
    fun scanPrefix(prefixLength: Int): Int {
        return prefixLength.coerceIn(24, 32)
    }

    fun hosts(ip: String, prefixLength: Int): List<String> {
        if (prefixLength !in 24..32) return emptyList()
        val value = parseIpv4(ip) ?: return emptyList()
        val bits = 32 - prefixLength
        val count = 1 shl bits
        if (count > 256) return emptyList()
        val mask = if (bits == 0) 0xffffffffL else (0xffffffffL shl bits) and 0xffffffffL
        val network = value and mask
        val start = if (count <= 2) network else network + 1
        val endExclusive = if (count <= 2) network + count else network + count - 1
        val hosts = ArrayList<String>()
        var candidate = start
        while (candidate < endExclusive) {
            if (candidate != value) hosts.add(formatIpv4(candidate))
            candidate++
        }
        return hosts
    }

    fun parseIpv4(ip: String): Long? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    fun formatIpv4(value: Long): String {
        return "${(value shr 24) and 0xff}.${(value shr 16) and 0xff}.${(value shr 8) and 0xff}.${value and 0xff}"
    }
}
