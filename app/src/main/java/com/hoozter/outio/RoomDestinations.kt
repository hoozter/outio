package com.hoozter.outio

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class RoomDestination(val rooms: List<Room>, val group: SonosGroup? = null) {
    val ids = rooms.mapTo(linkedSetOf(), Room::id)
    val title = rooms.joinToString(" + ") { it.name }
}

internal fun roomDestinations(rooms: List<Room>, topology: Topology): List<RoomDestination> {
    val displayed = mutableSetOf<String>()
    return rooms.mapNotNull { room ->
        if (!displayed.add(room.id)) return@mapNotNull null
        val group = topology.groupFor(room.id)
        val members = rooms.filter { it.id in group?.members.orEmpty() }
            .sortedBy { it.id != group?.coordinator }
        if (group == null || members.size < 2) {
            RoomDestination(listOf(room))
        } else {
            displayed.addAll(members.map(Room::id))
            RoomDestination(members, group)
        }
    }
}

internal fun destinationAudio(ids: Set<String>, audio: Map<String, RoomAudio>): RoomAudio? {
    val available = ids.mapNotNull(audio::get)
    if (available.isEmpty() || available.size != ids.size) return null
    return RoomAudio(available.map(RoomAudio::volume).average().roundToInt(), available.all(RoomAudio::muted))
}

internal fun shiftGroupVolumes(volumes: List<Int>, target: Int): List<Int> {
    if (volumes.isEmpty()) return emptyList()
    val desired = target.coerceIn(0, 100) * volumes.size
    val current = volumes.sum()
    val steps = if (desired >= current) 0..100 else 0 downTo -100
    val delta = steps.minBy { shift ->
        abs(desired - volumes.sumOf { (it + shift).coerceIn(0, 100) })
    }
    return volumes.map { (it + delta).coerceIn(0, 100) }
}
