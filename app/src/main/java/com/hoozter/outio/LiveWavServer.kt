package com.hoozter.outio

import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class LiveWavServer(
    address: Inet4Address,
    port: Int = 8090,
    private val httpContentType: String = "audio/wav",
    private val castCors: Boolean = false
) : AutoCloseable {
    private val pushed = CopyOnWriteArraySet<(ByteArray) -> Unit>()
    private val slowConnections = java.util.concurrent.atomic.AtomicLong()
    val interruptions: Long get() = slowConnections.get()

    private val listener = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(address, port))
    }
    private val sockets = CopyOnWriteArraySet<Socket>()
    private val clients = CopyOnWriteArraySet<Client>()
    private val delivered = ConcurrentHashMap.newKeySet<InetAddress>()
    private val secret = UUID.randomUUID().toString()
    private val target = "/stream.wav?cast=$secret"
    val uri = "http://${address.hostAddress}:${listener.localPort}$target"

    @Volatile
    private var allowed = emptySet<InetAddress>()

    private class Client(val socket: Socket) {
        val chunks = ArrayBlockingQueue<ByteArray>(24)
    }

    init {
        thread(name = "Outio WAV listener", isDaemon = true, block = ::acceptClients)
    }

    private fun acceptClients() {
        while (!listener.isClosed) {
            val socket = try {
                listener.accept()
            } catch (error: java.io.IOException) {
                if (!listener.isClosed) android.util.Log.w("Outio", "WAV listener stopped", error)
                break
            }
            if (listener.isClosed || socket.inetAddress !in allowed || sockets.size >= 12) {
                socket.close()
                continue
            }
            sockets += socket
            if (listener.isClosed) socket.close()
            thread(name = "Outio WAV client", isDaemon = true) { serve(socket) }
        }
    }

    fun allow(addresses: Set<InetAddress>) {
        allowed = addresses
        sockets.filter { it.inetAddress !in addresses }.forEach { runCatching { it.close() } }
    }

    fun deliveredTo(address: InetAddress) = address in delivered
    fun awaitFreshConnection(address: InetAddress) { delivered.remove(address) }

    fun attach(consumer: (ByteArray) -> Unit) { pushed += consumer }
    fun detach(consumer: (ByteArray) -> Unit) { pushed -= consumer }

    fun publish(chunk: ByteArray) {
        for (consumer in pushed) consumer(chunk)
        for (client in clients) {
            if (!client.chunks.offer(chunk)) {
                slowConnections.incrementAndGet()
                clients -= client
                runCatching { client.socket.close() }
            }
        }
    }

    private fun serve(socket: Socket) {
        val client = Client(socket)
        try {
            socket.soTimeout = 2_500
            socket.sendBufferSize = 32_768
            val input = BufferedInputStream(socket.getInputStream())
            val request = input.httpLine().split(' ')
            val headers = input.httpHeaders()
            val output = socket.getOutputStream()
            if (request.size != 3 || request[1] != target || request[0] !in setOf("GET", "HEAD", "OPTIONS")) {
                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val cors = if (castCors) "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                "Access-Control-Allow-Private-Network: true\r\n" else ""
            if (request[0] == "OPTIONS") {
                output.write(("HTTP/1.1 ${if (castCors) "204 No Content" else "405 Method Not Allowed"}\r\n" +
                    cors + "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                return
            }
            // The WAV size is provisional. Sonos can probe the declared tail while opening it.
            val range = headers["range"]
            if (range != null && range != "bytes=0-") {
                output.write(("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    cors + "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                return
            }
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: $httpContentType\r\n" +
                cors + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            if (request[0] == "HEAD") return
            output.write(wavHeader())
            clients += client
            while (!socket.isClosed) {
                val data = client.chunks.poll(3, TimeUnit.SECONDS) ?: break
                output.write(data)
                delivered += socket.inetAddress
            }
        } catch (_: java.io.IOException) {
            // The speaker can reconnect after cancelling a request or losing its Wi-Fi link.
        } catch (_: IllegalArgumentException) {
            // Incomplete or malformed HTTP request.
        } catch (_: IllegalStateException) {
            // Request exceeds HTTP line or header limits.
        } finally {
            clients -= client
            sockets -= socket
            runCatching { socket.close() }
        }
    }

    override fun close() {
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        clients.clear()
        pushed.clear()
    }

    companion object {
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val FRAME_BYTES = CHANNELS * 2

        fun wavHeader(): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(0x7FFFFFF0)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(CHANNELS.toShort())
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * FRAME_BYTES)
            putShort(FRAME_BYTES.toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(0x7FFFFFF0 - 36)
        }.array()
    }
}
