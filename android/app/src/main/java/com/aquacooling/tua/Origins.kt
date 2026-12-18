package com.aquacooling.tua

import java.net.URI
import java.net.URISyntaxException

object Origins {
    const val DEFAULT_PORT = 8741

    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val lower = trimmed.lowercase()
        val specified = lower.startsWith("http://") || lower.startsWith("https://")
        if (!specified && lower.contains("://")) return null
        val candidate = if (specified) trimmed else "https://$trimmed"
        val uri = try {
            URI(candidate)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) return null
        val explicit = explicitPort(trimmed)
        val port = when {
            explicit -> uri.port
            else -> DEFAULT_PORT
        }
        if (port !in 1..65535) return null
        val literal = if (host.contains(':')) "[${host.substringBefore('%')}]" else host
        val authority = when {
            scheme == "http" && port == 80 -> literal
            scheme == "https" && port == 443 -> literal
            else -> "$literal:$port"
        }
        return "$scheme://$authority"
    }

    fun withScheme(origin: String, scheme: String): String {
        val uri = URI(origin)
        val port = if (uri.port == -1) DEFAULT_PORT else uri.port
        val host = uri.host ?: return origin
        val literal = if (host.contains(':')) "[${host.substringBefore('%')}]" else host
        return "$scheme://$literal:$port"
    }

    fun shortLabel(origin: String): String {
        val uri = try {
            URI(origin)
        } catch (_: URISyntaxException) {
            return origin
        }
        val host = uri.host ?: return origin
        val literal = if (host.contains(':')) "[${host.substringBefore('%')}]" else host
        val port = uri.port
        val omitted = port == -1 || port == DEFAULT_PORT ||
            (uri.scheme == "https" && port == 443) ||
            (uri.scheme == "http" && port == 80)
        return if (omitted) literal else "$literal:$port"
    }

    private fun explicitPort(raw: String): Boolean {
        var rest = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .removePrefix("HTTP://")
            .removePrefix("HTTPS://")
            .substringBefore("/")
        rest = rest.substringBefore("?")
        if (rest.startsWith("[")) {
            val end = rest.indexOf(']')
            if (end < 0) return false
            return rest.getOrNull(end + 1) == ':'
        }
        val colon = rest.lastIndexOf(':')
        if (colon < 0) return false
        val port = rest.substring(colon + 1)
        return port.isNotEmpty() && port.all { it.isDigit() }
    }
}
