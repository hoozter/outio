package com.hoozter.outio

import org.w3c.dom.Element
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI

internal class ReceiverHttpException(val status: Int, val code: Int?, message: String) : IllegalStateException(message)

internal class LocalHttp(private val link: WifiLink) {
    fun soap(endpoint: URI, type: String, action: String, vararg args: Pair<String, String>): Element {
        val body = buildString {
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$action xmlns:u=\"$type\">")
            for ((name, value) in args) append("<$name>${escape(value)}</$name>")
            append("</u:$action></s:Body></s:Envelope>")
        }
        return xml(request(endpoint, body, "$type#$action"))
    }

    fun request(endpoint: URI, body: String? = null, action: String? = null): String {
        val host = requireNotNull(endpoint.host)
        require(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}").matches(host))
        val address = InetAddress.getByName(host)
        val port = endpoint.port.takeIf { it > 0 } ?: 80
        val path = endpoint.rawPath.orEmpty().ifEmpty { "/" } + (endpoint.rawQuery?.let { "?$it" } ?: "")
        require(endpoint.scheme == "http" && endpoint.userInfo == null && endpoint.rawFragment == null)
        require(link.permits(address) && path.startsWith("/") && path.none { it.isWhitespace() })
        val bytes = body?.toByteArray(Charsets.UTF_8)
        return link.network.socketFactory.createSocket().use { socket ->
            socket.soTimeout = if (action?.endsWith("#Play") == true) 5_000 else 1_800
            socket.connect(InetSocketAddress(address, port), 1_200)
            val headers = buildString {
                append("${if (body == null) "GET" else "POST"} $path HTTP/1.1\r\n")
                append("Host: ${address.hostAddress}:$port\r\nConnection: close\r\n")
                if (bytes != null) {
                    append("Content-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: ${bytes.size}\r\n")
                    append("SOAPACTION: \"$action\"\r\n")
                }
                append("\r\n")
            }
            socket.getOutputStream().apply {
                write(headers.toByteArray(Charsets.US_ASCII))
                if (bytes != null) write(bytes)
                flush()
            }
            val input = BufferedInputStream(socket.getInputStream())
            val status = input.httpLine().split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("Invalid receiver response")
            val fields = input.httpHeaders()
            val response = input.httpBody(fields)
            if (status !in 200..299) {
                val detail = runCatching { xml(response).value("errorCode") }.getOrDefault("")
                throw ReceiverHttpException(status, detail.toIntOrNull(),
                    "Receiver ${action?.substringAfter('#') ?: "request"} failed ($status${if (detail.isBlank()) "" else "/$detail"})")
            }
            response
        }
    }
}

internal fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

internal fun InputStream.httpLine(): String {
    val line = ByteArrayOutputStream()
    repeat(8192) {
        val byte = read()
        require(byte >= 0) { "Incomplete HTTP line" }
        if (byte == 10) return line.toString("US-ASCII").trimEnd('\r')
        line.write(byte)
    }
    error("HTTP line too long")
}

internal fun InputStream.httpHeaders(): Map<String, String> {
    val headers = mutableMapOf<String, String>()
    repeat(64) {
        val line = httpLine()
        if (line.isEmpty()) return headers
        require(':' in line)
        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
    }
    error("Too many HTTP headers")
}

private fun InputStream.httpBody(headers: Map<String, String>): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    fun copy(count: Int?, limit: Int = 1_048_576) {
        require(count == null || count in 0..(limit - output.size()))
        var remaining = count
        while (remaining != 0) {
            val read = read(buffer, 0, minOf(buffer.size, remaining ?: buffer.size))
            if (read < 0) {
                require(remaining == null) { "Incomplete receiver response" }
                break
            }
            require(output.size() + read <= limit) { "Receiver response too large" }
            output.write(buffer, 0, read)
            remaining = remaining?.minus(read)
        }
    }
    if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) {
        while (true) {
            val size = httpLine().substringBefore(';').trim().toInt(16)
            if (size == 0) break
            copy(size)
            require(httpLine().isEmpty())
        }
    } else {
        copy(headers["content-length"]?.toInt())
    }
    return output.toString("UTF-8")
}
