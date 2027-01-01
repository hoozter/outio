package com.hoozter.outio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue

class LiveWavServerTest {
    @Test
    fun listenersCanStartIndependentlyOnTheSameAddress() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        LiveWavServer(loopback).use { first ->
            LiveWavServer(loopback).use { second ->
                assertNotEquals(URI(first.uri).port, URI(second.uri).port)
            }
        }
    }

    @Test
    fun sonosCanProbeTheTailAndStillOpenTheLiveFeed() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        LiveWavServer(loopback).use { server ->
            server.allow(setOf(loopback))
            val uri = URI(server.uri)
            val path = "${uri.rawPath}?${uri.rawQuery}"
            Socket(loopback, uri.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write(
                    "GET $path HTTP/1.1\r\nRange: bytes=2147483640-\r\n\r\n".toByteArray()
                )
                assertTrue(socket.getInputStream().httpLine().contains(" 416 "))
            }

            Socket(loopback, uri.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write("GET $path HTTP/1.1\r\n\r\n".toByteArray())
                val input = BufferedInputStream(socket.getInputStream())
                assertEquals("HTTP/1.1 200 OK", input.httpLine())
                assertEquals("audio/wav", input.httpHeaders()["content-type"])
                val header = input.readNBytes(44)
                assertEquals("RIFF", String(header, 0, 4))
                val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(2, fields.getShort(22).toInt())
                assertEquals(44_100, fields.getInt(24))
                assertEquals(16, fields.getShort(34).toInt())

                assertArrayEquals(ByteArray(4), input.readNBytes(4))
                val pcm = byteArrayOf(1, 2, 3, 4)
                server.publish(pcm)
                assertArrayEquals(pcm, nextAudioFrame(input))
                assertTrue(server.deliveredTo(loopback))
            }
        }
    }

    @Test
    fun silentSourceKeepsTheSameConnectionReadyForAudio() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        LiveWavServer(loopback).use { server ->
            server.allow(setOf(loopback))
            val uri = URI(server.uri)
            Socket(loopback, uri.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write("GET ${uri.rawPath}?${uri.rawQuery} HTTP/1.1\r\n\r\n".toByteArray())
                val input = BufferedInputStream(socket.getInputStream())
                assertEquals("HTTP/1.1 200 OK", input.httpLine())
                input.httpHeaders()
                assertEquals(44, input.readNBytes(44).size)

                val silence = ByteArray(LiveWavServer.SAMPLE_RATE * LiveWavServer.FRAME_BYTES * 4)
                assertArrayEquals(silence, input.readNBytes(silence.size))
                val first = byteArrayOf(1, 2, 3, 4)
                server.publish(first)
                assertArrayEquals(first, nextAudioFrame(input))
                assertArrayEquals(silence, input.readNBytes(silence.size))
                val second = byteArrayOf(5, 6, 7, 8)
                server.publish(second)
                assertArrayEquals(second, nextAudioFrame(input))
                assertEquals(0L, server.interruptions)
            }
        }
    }

    @Test
    fun recordsReceiverOpeningAndClosingWithoutTheStreamToken() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        val events = LinkedBlockingQueue<String>()
        LiveWavServer(loopback, diagnostic = { events.add(it) }).use { server ->
            server.allow(setOf(loopback))
            val uri = URI(server.uri)
            assertTrue(events.remove().contains("listening"))
            Socket(loopback, uri.port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write("GET ${uri.rawPath}?${uri.rawQuery} HTTP/1.1\r\n\r\n".toByteArray())
                val input = BufferedInputStream(socket.getInputStream())
                assertEquals("HTTP/1.1 200 OK", input.httpLine())
                input.httpHeaders()
                assertEquals(44, input.readNBytes(44).size)
                val opened = events.poll(2, TimeUnit.SECONDS).orEmpty()
                assertTrue(opened.contains("opened the live stream"))
                assertTrue(uri.rawQuery !in opened)
            }
            val closed = events.poll(2, TimeUnit.SECONDS).orEmpty()
            assertTrue(closed.contains("ended"))
            assertTrue(uri.rawQuery !in closed)
        }
    }

    private fun nextAudioFrame(input: BufferedInputStream): ByteArray {
        repeat(4_096) {
            val frame = input.readNBytes(LiveWavServer.FRAME_BYTES)
            assertEquals(LiveWavServer.FRAME_BYTES, frame.size)
            if (frame.any { it != 0.toByte() }) return frame
        }
        error("Expected audio after silence")
    }
}
