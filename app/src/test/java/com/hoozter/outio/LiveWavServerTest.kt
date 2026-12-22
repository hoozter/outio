package com.hoozter.outio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveWavServerTest {
    @Test
    fun sonosCanProbeTheTailAndStillOpenTheLiveFeed() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        LiveWavServer(loopback, 0).use { server ->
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

                val pcm = byteArrayOf(1, 2, 3, 4)
                val publisher = Thread {
                    repeat(10) {
                        if (!server.deliveredTo(loopback)) {
                            server.publish(pcm)
                            Thread.sleep(15)
                        }
                    }
                }
                publisher.start()
                assertArrayEquals(pcm, input.readNBytes(4))
                publisher.join()
                assertTrue(server.deliveredTo(loopback))
            }
        }
    }
}
