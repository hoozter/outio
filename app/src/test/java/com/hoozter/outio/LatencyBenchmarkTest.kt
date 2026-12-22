package com.hoozter.outio

import com.hoozter.outio.airplay.AirPlayFeatures
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyBenchmarkTest {
    @Test
    fun detectsSixSpacedTonesWithUnrelatedSoundPresent() {
        val delay = 580
        val origin = 2_000_000_000L
        val samples = (0..1_660).map { i ->
            val millis = i * 10
            val tone = PulseProbe.offsets.any { millis in (it + delay)..(it + delay + 35) }
            val noise = millis in 6050..6080 || millis in 12700..12730
            PulseProbe.Point(origin + millis * 1_000_000L, if (tone || noise) 150.0 else 1.0)
        }
        assertEquals(List(6) { delay }, PulseProbe.delays(origin, samples))
    }

    @Test
    fun ambientNoiseCannotProduceALatencyResult() {
        val samples = (0..1_500).map { i ->
            PulseProbe.Point(i * 10_000_000L, if (i in 200..204 || i in 740..745) 50.0 else 0.0)
        }
        assertTrue(PulseProbe.delays(0, samples).isEmpty())
    }

    @Test
    fun recommendsFasterStableMethodAndIgnoresTransportInterruptions() {
        val sonos = BenchmarkResult(StreamProfile.Sonos, delays = List(6) { 580 })
        val unstable = BenchmarkResult(StreamProfile.AirPlayFast, delays = List(6) { 95 }, interruptions = 1)
        val stable = BenchmarkResult(StreamProfile.AirPlay, delays = List(6) { 340 })
        val report = report(sonos, unstable, stable)
        assertEquals(StreamProfile.AirPlay, report.recommendation?.profile)
        assertNull(report.copy(results = listOf(sonos)).recommendation)
    }

    @Test
    fun closeResultsDoNotJustifySwitching() {
        val sonos = BenchmarkResult(StreamProfile.Sonos, delays = listOf(580, 600, 585, 570, 590, 575))
        val air = BenchmarkResult(StreamProfile.AirPlay, delays = List(6) { 570 })
        assertNull(report(sonos, air).recommendation)
    }

    @Test
    fun groupedComparisonUsesCoordinatorRoutesAndPreservesMembers() {
        val first = Room("edith", "Edith", "Sonos", InetAddress.getByName("192.0.2.1") as Inet4Address,
            mapOf(CastProtocol.Sonos to ReceiverRoute.Sonos,
                CastProtocol.AirPlay to ReceiverRoute.AirPlay(7000, AirPlayFeatures(0, false))))
        val second = Room("elsa", "Elsa", "Sonos", InetAddress.getByName("192.0.2.2") as Inet4Address)
        val members = setOf(first.id, second.id)
        val state = OutioState(rooms = listOf(first, second),
            topology = Topology(listOf(SonosGroup(first.id, members))), selection = listOf(second.id, first.id))

        val target = requireNotNull(state.benchmarkTarget())
        assertEquals(first, target.room)
        assertEquals(members, target.members)
        assertEquals(listOf(StreamProfile.Sonos, StreamProfile.AirPlay, StreamProfile.AirPlayFast), target.profiles)
    }

    @Test
    fun volumeRampIsBoundedEvenIfPreviousPlaybackWasLoudOrSilent() {
        assertEquals(14, BenchmarkLevel.initial(0))
        assertEquals(22, BenchmarkLevel.initial(100))
        assertEquals(26, BenchmarkLevel.increase(22))
        assertEquals(26, BenchmarkLevel.increase(26))
    }

    private fun report(vararg results: BenchmarkResult) =
        BenchmarkReport("kitchen", listOf("kitchen"), "Kitchen", true, results.map(BenchmarkResult::profile), results.toList())
}
