package com.hoozter.outio.airplay

import com.hoozter.outio.WifiLink
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlin.concurrent.thread

/** A unicast IEEE 802.1AS clock for a single AirPlay receiver. */
internal class AirPlayPtpClock(private val receiver: InetAddress, link: WifiLink) : Closeable {
    val identity = SecureRandom().nextLong().ushr(1)
    private val monoOrigin = System.nanoTime()
    private val unixOrigin = System.currentTimeMillis() * 1_000_000L
    fun now() = unixOrigin + (System.nanoTime() - monoOrigin)

    private val events = bind(link, EVENT_PORT)
    private val general = try {
        bind(link, GENERAL_PORT)
    } catch (error: Exception) {
        events.close()
        throw error
    }

    @Volatile private var firstProbe = 0L
    @Volatile private var lastProbe = 0L
    val synchronized get() = firstProbe != 0L && now() - firstProbe >= 1_500_000_000L &&
        now() - lastProbe < 5_000_000_000L

    private val worker = thread(name = "AirPlay PTP", isDaemon = true) { runClock() }

    private fun runClock() {
        var sequence = 0
        var next = now()
        val incoming = DatagramPacket(ByteArray(512), 512)
        while (!events.isClosed) {
            try {
                val time = now()
                if (time >= next) {
                    if (sequence % 8 == 0) announce(sequence / 8)
                    sendSync(sequence++)
                    next = time + 125_000_000L
                }
                incoming.length = incoming.data.size
                events.receive(incoming)
                if (incoming.address == receiver && incoming.length >= HEADER &&
                    incoming.data[0].toInt() ushr 4 == 1 && incoming.data[1].toInt() and 15 == 2 &&
                    incoming.data[4] == 0.toByte()) {
                    answerDelay(incoming.data, now())
                }
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: SocketException) {
                if (!events.isClosed) android.util.Log.w("OutioAirPlay", "AirPlay timing socket failed", error)
                return
            } catch (error: java.io.IOException) {
                if (!events.isClosed) android.util.Log.w("OutioAirPlay", "AirPlay timing I/O failed", error)
                return
            }
        }
    }

    private fun announce(sequence: Int) {
        val packet = header(0xB, 76, sequence, logInterval = 0)
        packet.position(HEADER + 13)
        packet.put(128.toByte()).put(6).put(0x21).putShort(0x436A).put(128.toByte())
            .putLong(identity).putShort(0).put(0x20)
            .putShort(8).putShort(8).putLong(identity)
        send(general, GENERAL_PORT, packet)
    }

    private fun sendSync(sequence: Int) {
        send(events, EVENT_PORT, header(0, 44, sequence, twoStep = true))
        val follow = header(8, 96, sequence)
        follow.putTime(now())
        follow.putShort(3).putShort(28).putInt(0x0080C200).putShort(1)
        follow.position(76)
        follow.putShort(3).putShort(16).putInt(0x000D9300).putShort(4).putLong(identity)
        send(general, GENERAL_PORT, follow)
    }

    private fun answerDelay(request: ByteArray, received: Long) {
        val kind = request[0].toInt() and 15
        if (kind != 1 && kind != 2) return
        val sequence = ByteBuffer.wrap(request).getShort(30).toInt() and 0xFFFF
        fun reply(type: Int, time: Long, twoStep: Boolean) =
            header(type, 54, sequence, twoStep).putTime(time).put(request, 20, 10)
        if (kind == 1) {
            send(general, GENERAL_PORT, reply(9, received, true))
        } else {
            send(events, EVENT_PORT, reply(3, received, true))
            send(general, GENERAL_PORT, reply(0xA, now(), false))
        }
        lastProbe = received
        if (firstProbe == 0L) {
            firstProbe = received
            android.util.Log.d("OutioAirPlay", "AirPlay receiver $receiver is measuring the PTP clock")
        }
    }

    private fun header(type: Int, size: Int, seq: Int, twoStep: Boolean = false, logInterval: Int = -3): ByteBuffer =
        ByteBuffer.allocate(size).apply {
            put((0x10 or type).toByte()).put(2).putShort(size.toShort())
            position(6)
            putShort(if (twoStep) 0x0608 else 0x0408)
            position(20)
            putLong(identity).putShort(0x8005.toShort()).putShort(seq.toShort()).put(0).put(logInterval.toByte())
        }

    private fun ByteBuffer.putTime(nanos: Long): ByteBuffer {
        val seconds = nanos / 1_000_000_000L
        return putShort((seconds ushr 32).toShort()).putInt(seconds.toInt())
            .putInt((nanos % 1_000_000_000L).toInt())
    }

    private fun send(socket: DatagramSocket, port: Int, packet: ByteBuffer) {
        socket.send(DatagramPacket(packet.array(), packet.capacity(), receiver, port))
    }

    override fun close() {
        events.close()
        general.close()
        worker.interrupt()
    }

    companion object {
        private const val HEADER = 34
        private const val EVENT_PORT = 319
        private const val GENERAL_PORT = 320

        private fun bind(link: WifiLink, port: Int) = DatagramSocket(null).apply {
            try {
                link.network.bindSocket(this)
                bind(InetSocketAddress(link.address, port))
                soTimeout = 30
            } catch (error: Exception) {
                close()
                throw error
            }
        }
    }
}
