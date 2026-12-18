package com.aquacooling.tua

import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class FoundPi(val origin: String, val name: String)

data class PiName(val name: String)

data class Probe(val origin: String, val name: String)

object Identity {
    fun read(body: String, marker: String?): PiName? {
        val app = jsonStringField(body, "app")
        val marked = marker == "1"
        if (app != "tua" && !marked) return null
        if (app != null && app != "tua") return null
        val name = jsonStringField(body, "name")?.trim().orEmpty().ifEmpty { "TUA" }
        return PiName(name)
    }

    /**
     * Confirm a Pi, trying HTTPS first. The workbench certificate is signed by the
     * Pi itself, so this probe accepts that certificate and then requires the TUA
     * identity. A page that is not TUA is ignored.
     */
    fun fetch(origin: String, connectMs: Int = 800, readMs: Int = 800): Probe? {
        val https = Origins.withScheme(origin, "https")
        val http = Origins.withScheme(origin, "http")
        for (candidate in listOf(https, http).distinct()) {
            readApi(candidate, connectMs, readMs)?.let { return Probe(candidate, it.name) }
        }
        for (candidate in listOf(https, http).distinct()) {
            readPage(candidate, connectMs, readMs)?.let { return Probe(candidate, it.name) }
        }
        return null
    }

    fun pageName(body: String): PiName? {
        if (!body.contains("class=\"brand-mark\">TUA")) return null
        return PiName("TUA")
    }

    private fun readApi(origin: String, connectMs: Int, readMs: Int): PiName? {
        val connection = open("$origin/api/tua", connectMs, readMs).apply {
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (connection.responseCode != 200) return null
            val marker = connection.getHeaderField("X-TUA")
            read(readSome(connection), marker)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun readPage(origin: String, connectMs: Int, readMs: Int): PiName? {
        val connection = open("$origin/", connectMs, readMs)
        return try {
            if (connection.responseCode != 200) return null
            pageName(readSome(connection))
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        if (connection is HttpsURLConnection) {
            connection.sslSocketFactory = socketFactory
            connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        connection.connectTimeout = connectMs
        connection.readTimeout = readMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        return connection
    }

    private val socketFactory by lazy {
        val trust = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        SSLContext.getInstance("TLS").apply {
            init(null, trust, SecureRandom())
        }.socketFactory
    }

    private fun readSome(connection: HttpURLConnection): String {
        return connection.inputStream.use { input ->
            val buffer = ByteArray(16384)
            val read = input.read(buffer)
            if (read <= 0) "" else String(buffer, 0, read, Charsets.UTF_8)
        }
    }

    fun jsonStringField(body: String, key: String): String? {
        val needle = "\"$key\""
        var from = 0
        while (from < body.length) {
            val at = body.indexOf(needle, from)
            if (at < 0) return null
            var index = at + needle.length
            while (index < body.length && body[index].isWhitespace()) index++
            if (index >= body.length || body[index] != ':') {
                from = at + needle.length
                continue
            }
            index++
            while (index < body.length && body[index].isWhitespace()) index++
            if (index >= body.length || body[index] != '"') return null
            index++
            val out = StringBuilder()
            while (index < body.length) {
                val char = body[index]
                if (char == '\\') {
                    if (index + 1 >= body.length) return null
                    when (val next = body[index + 1]) {
                        '"', '\\', '/' -> out.append(next)
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        else -> out.append(next)
                    }
                    index += 2
                    continue
                }
                if (char == '"') return out.toString()
                out.append(char)
                index++
            }
            return null
        }
        return null
    }
}
