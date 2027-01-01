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
            ReceiverEndpoint(tvIp, "cast:tv", "TV", "", CastProtocol.GoogleCast, ReceiverRoute.GoogleCast("tv")),
            ReceiverEndpoint(kitchenIp, "dlna:kitchen", "Kitchen", "", CastProtocol.Dlna,
                ReceiverRoute.Dlna(service, null, null))
        )
        val rooms = mergeReceivers(listOf(kitchen), found)
        assertEquals(2, rooms.size)
        assertEquals("RINCON_KITCHEN", rooms.first().id)
        assertEquals(setOf(CastProtocol.Sonos, CastProtocol.AirPlay, CastProtocol.Dlna), rooms.first().routes.keys)
        assertTrue(CastProtocol.GoogleCast in rooms.last().routes)
    }

    @Test
    fun retriesMissingSonosOnceWithoutLosingDlnaOrKeepingAnOldWarning() {
        val ip = address("192.0.2.10")
        val service = ReceiverRoute.Dlna.Service("urn:schemas-upnp-org:service:AVTransport:1",
            URI("http://192.0.2.10:1400/MediaRenderer/AVTransport/Control"))
        val dlna = ReceiverEndpoint(ip, "dlna:kitchen", "Kitchen", "", CastProtocol.Dlna,
            ReceiverRoute.Dlna(service, null, null))
        val empty = Discovery(emptyList(), Topology(emptyList()), emptyList())
        val first = empty.copy(dlna = listOf(dlna), sonosIssue = SonosDiscoveryIssue.TimedOut)
        val room = Room("RINCON_KITCHEN", "Kitchen", "Bookshelf", ip)
        val found = empty.copy(rooms = listOf(room), topology = Topology(listOf(SonosGroup(room.id, setOf(room.id)))))

        assertEquals(first, first.retryMissingSonos { empty })
        val complete = first.retryMissingSonos { found }
        assertEquals(found.copy(dlna = listOf(dlna)), complete)
        assertEquals(complete, complete.retryMissingSonos { error("Successful scans should not retry") })
    }

    private fun address(ip: String) = InetAddress.getByName(ip) as Inet4Address
}
