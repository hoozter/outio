package com.hoozter.outio

import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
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
    private val httpContentType: String = "audio/wav",
    protocol: CastProtocol? = null,
    private val diagnostic: ((String) -> Unit)? = null
) : AutoCloseable {
    private val castCors = protocol == CastProtocol.GoogleCast
    // At 4 KiB per capture read, 96 chunks cover about 2.2 seconds without delaying initial sends.
    private val clientQueueChunks = if (protocol == CastProtocol.Sonos) 96 else 24
    private val pushed = CopyOnWriteArraySet<(ByteArray) -> Unit>()
    private val slowConnections = java.util.concurrent.atomic.AtomicLong()
    val interruptions: Long get() = slowConnections.get()

    // Let Android choose a free port, then advertise it in the stream URL.
    private val listener = ServerSocket(0, 0, address)
    private val sockets = CopyOnWriteArraySet<Socket>()
    private val clients = CopyOnWriteArraySet<Client>()
    private val delivered = ConcurrentHashMap.newKeySet<InetAddress>()
    private val secret = UUID.randomUUID().toString()
    private val target = "/stream.wav?cast=$secret"
    val uri = "http://${address.hostAddress}:${listener.localPort}$target"

    @Volatile
    private var allowed = emptySet<InetAddress>()

    private class Client(val socket: Socket, queueChunks: Int) {
        val chunks = ArrayBlockingQueue<ByteArray>(queueChunks)
    }

    init {
        reportEvent("Live stream listening at ${address.hostAddress}:${listener.localPort}")
        thread(name = "Outio WAV listener", isDaemon = true, block = ::acceptClients)
    }

    private fun acceptClients() {
        while (!listener.isClosed) {
            val socket = try {
                listener.accept()
            } catch (error: java.io.IOException) {
                if (!listener.isClosed) {
                    android.util.Log.w("Outio", "WAV listener stopped", error)
                    reportEvent("Live stream listener failed: ${error.diagnosticType()}")
                }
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
    fun serving(address: InetAddress) = clients.any { it.socket.inetAddress == address && !it.socket.isClosed }
    fun awaitFreshConnection(address: InetAddress) { delivered.remove(address) }

    fun reportEvent(event: String) { diagnostic?.invoke(event) }

    fun attach(consumer: (ByteArray) -> Unit) { pushed += consumer }
    fun detach(consumer: (ByteArray) -> Unit) { pushed -= consumer }

    fun publish(chunk: ByteArray) {
        for (consumer in pushed) consumer(chunk)
        for (client in clients) {
            if (!client.chunks.offer(chunk)) {
                slowConnections.incrementAndGet()
                clients -= client
                runCatching { client.socket.close() }
                android.util.Log.w("Outio", "Live WAV connection closed because its receiver fell behind")
                reportEvent("Closed live stream to ${client.socket.inetAddress.hostAddress}: receiver queue filled")
            }
        }
    }

    private fun serve(socket: Socket) {
        val client = Client(socket, clientQueueChunks)
        var streaming = false
        var audioBytes = 0L
        var silenceBytes = 0L
        var end = "local socket closed"
        try {
            socket.soTimeout = 2_500
            socket.sendBufferSize = 32_768
            val input = BufferedInputStream(socket.getInputStream())
            val request = input.httpLine().split(' ')
            val headers = input.httpHeaders()
            val output = socket.getOutputStream()
            if (request.size != 3 || request[1] != target || request[0] !in setOf("GET", "HEAD", "OPTIONS")) {
                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                reportEvent("Live stream request from ${socket.inetAddress.hostAddress} returned HTTP 404")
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
                reportEvent("Live stream request from ${socket.inetAddress.hostAddress} returned HTTP 416")
                return
            }
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: $httpContentType\r\n" +
                cors + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            if (request[0] == "HEAD") return
            output.write(wavHeader())
            streaming = true
            reportEvent("Receiver ${socket.inetAddress.hostAddress} opened the live stream")
            clients += client
            var waitingForAudio = false
            while (!socket.isClosed) {
                // Give an active capture a little headroom for scheduling jitter. During a pause,
                // send silence at the PCM rate until real audio arrives or the socket closes.
                val wait = if (waitingForAudio) SILENCE_INTERVAL_NS else 2 * SILENCE_INTERVAL_NS
                val data = client.chunks.poll(wait, TimeUnit.NANOSECONDS)
                waitingForAudio = data == null
                output.write(data ?: SILENCE)
                if (data == null) silenceBytes += SILENCE.size else audioBytes += data.size
                delivered += socket.inetAddress
            }
        } catch (error: java.io.IOException) {
            // The speaker can reconnect after cancelling a request or losing its Wi-Fi link.
            if (!socket.isClosed) end = "socket I/O failure (${error.diagnosticType()})"
        } catch (_: IllegalArgumentException) {
            // Incomplete or malformed HTTP request.
        } catch (_: IllegalStateException) {
            // Request exceeds HTTP line or header limits.
        } finally {
            if (streaming) {
                reportEvent("Live stream to ${socket.inetAddress.hostAddress} ended: $end; " +
                    "wrote $audioBytes PCM bytes and $silenceBytes filler bytes")
            }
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
        private const val SILENCE_FRAMES = 1_024
        private const val SILENCE_INTERVAL_NS = SILENCE_FRAMES * 1_000_000_000L / SAMPLE_RATE
        private val SILENCE = ByteArray(SILENCE_FRAMES * FRAME_BYTES)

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
