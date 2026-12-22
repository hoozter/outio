package com.hoozter.outio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class RoomDestinationsTest {
    private fun room(id: String, host: Int) =
        Room(id, id, "", InetAddress.getByName("192.0.2.$host") as Inet4Address)

    @Test
    fun groupsCollapseToOneDestinationAndKeepTheCoordinatorFirst() {
        val edith = room("Edith", 1)
        val elsa = room("Elsa", 2)
        val kitchen = room("Kitchen", 3)
        val group = SonosGroup(edith.id, setOf(edith.id, elsa.id))
        val destinations = roomDestinations(listOf(elsa, edith, kitchen), Topology(listOf(group)))
        assertEquals(listOf("Edith + Elsa", "Kitchen"), destinations.map(RoomDestination::title))
        assertEquals(group, destinations.first().group)
    }

    @Test
    fun groupVolumePreservesTheOffsetUntilARoomReachesALimit() {
        assertEquals(listOf(17, 25), shiftGroupVolumes(listOf(10, 18), 21))
        assertEquals(listOf(20, 100), shiftGroupVolumes(listOf(0, 100), 60))
        assertEquals(listOf(0, 0), shiftGroupVolumes(listOf(10, 18), 0))
        assertEquals(listOf(100, 100), shiftGroupVolumes(listOf(10, 18), 100))
    }

    @Test
    fun unavailableMembersDoNotExposeAGroupSlider() {
        val audio = mapOf("Edith" to RoomAudio(10, true), "Elsa" to RoomAudio(14, false))
        assertEquals(RoomAudio(12, false), destinationAudio(audio.keys, audio))
        assertNull(destinationAudio(audio.keys + "Kitchen", audio))
    }
}
