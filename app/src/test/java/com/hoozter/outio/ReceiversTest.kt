package com.hoozter.outio

import com.hoozter.outio.airplay.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI

class ReceiversTest {
    @Test
    fun mergesAirPlayAndDlnaIntoTheExistingSonosRoom() {
        val kitchenIp = address("192.0.2.10")
        val tvIp = address("192.0.2.11")
        val kitchen = Room("RINCON_KITCHEN", "Kitchen", "Bookshelf", kitchenIp)
        val service = ReceiverRoute.Dlna.Service("urn:schemas-upnp-org:service:AVTransport:1",
            URI("http://192.0.2.10:1400/MediaRenderer/AVTransport/Control"))
        val found = listOf(
            ReceiverEndpoint(kitchenIp, "airplay:kitchen", "Kitchen", "", CastProtocol.AirPlay,
                ReceiverRoute.AirPlay(7000, AirPlayFeatures(0, false))),
            ReceiverEndpoint(tvIp, "cast:tv", "TV", "", CastProtocol.GoogleCast, ReceiverRoute.GoogleCast("route-tv")),
            ReceiverEndpoint(kitchenIp, "dlna:kitchen", "Kitchen", "", CastProtocol.Dlna,
                ReceiverRoute.Dlna(service, null, null))
        )
        val rooms = mergeReceivers(listOf(kitchen), found)
        assertEquals(2, rooms.size)
        assertEquals("RINCON_KITCHEN", rooms.first().id)
        assertEquals(setOf(CastProtocol.Sonos, CastProtocol.AirPlay, CastProtocol.Dlna), rooms.first().routes.keys)
        assertTrue(CastProtocol.GoogleCast in rooms.last().routes)
    }

    private fun address(ip: String) = InetAddress.getByName(ip) as Inet4Address
}
