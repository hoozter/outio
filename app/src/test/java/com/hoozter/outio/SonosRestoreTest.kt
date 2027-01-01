package com.hoozter.outio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonosRestoreTest {
    @Test
    fun detachesAnOriginalCoordinatorBeforeReturningOtherRooms() {
        val original = listOf(SonosGroup("A", setOf("A", "B")), SonosGroup("C", setOf("C", "D")))
        val cast = listOf(SonosGroup("B", setOf("B", "A", "C", "D")))
        assertEquals(
            listOf(SonosGroupMove("A", null), SonosGroupMove("C", null), SonosGroupMove("D", null),
                SonosGroupMove("B", "A"), SonosGroupMove("D", "C")),
            planSonosGroupRestore(original, cast)
        )
    }

    @Test
    fun leavesExistingGroupMembershipAlone() {
        val original = listOf(SonosGroup("A", setOf("A", "B")), SonosGroup("C", setOf("C")))
        val cast = listOf(SonosGroup("A", setOf("A", "B", "C")))
        assertEquals(listOf(SonosGroupMove("C", null)), planSonosGroupRestore(original, cast))
        assertEquals(emptyList<SonosGroupMove>(), planSonosGroupRestore(original, original))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsGroupsWithAnUnexpectedRoom() {
        planSonosGroupRestore(listOf(SonosGroup("A", setOf("A"))), listOf(SonosGroup("A", setOf("A", "B"))))
    }

    @Test
    fun onlyRecognizesTheCoordinatorsLocalQueueAndValidSeekTimes() {
        assertTrue(isLocalSonosQueue("x-rincon-queue:RINCON_A#0", "RINCON_A"))
        assertFalse(isLocalSonosQueue("x-rincon-queue:RINCON_A#34", "RINCON_A"))
        assertFalse(isLocalSonosQueue("x-rincon-queue:RINCON_B#0", "RINCON_A"))
        assertEquals("02:18:54", sonosPosition("2:18:54"))
        assertNull(sonosPosition("NOT_IMPLEMENTED"))
        assertNull(sonosPosition("1:99:00"))
    }

    @Test
    fun separatesProviderQueuesFromSourcesTheSpeakerCanReopen() {
        val room = "RINCON_A"
        assertEquals(SonosSourceKind.LOCAL_QUEUE, sonosSourceKind("x-rincon-queue:$room#0", room, null))
        assertEquals(SonosSourceKind.CLOUD_QUEUE, sonosSourceKind("x-rincon-queue:$room#7", room, null))
        assertEquals(SonosSourceKind.UNKNOWN, sonosSourceKind("x-rincon-queue:RINCON_B#0", room, null))
        assertEquals(SonosSourceKind.RADIO, sonosSourceKind("x-sonosapi-stream:example", room, null))
        assertEquals(SonosSourceKind.DIRECT_TRACK, sonosSourceKind("x-file-cifs://host/book.mp3", room, null))
        assertEquals(SonosSourceKind.DIRECT_TRACK, sonosSourceKind("https://example.test/track", room, "00:02:30"))
        assertEquals(SonosSourceKind.UNKNOWN, sonosSourceKind("https://example.test/live", room, "00:00:00"))
    }

    @Test
    fun replayDetailsStayWithTheirCurrentCast() {
        val runtime = SonosRestoreRuntime { }
        val replay = SonosReplaySource("http://host/book.mp3", "")
        runtime.remember("cast1", "roomA", replay)
        assertEquals(replay, runtime.source("cast1", "roomA"))
        assertNull(runtime.source("cast2", "roomA"))
        runtime.remember("cast2", "roomB", replay)
        assertNull(runtime.source("cast1", "roomA"))
        runtime.clear("cast2")
        assertNull(runtime.source("cast2", "roomB"))
    }
}
