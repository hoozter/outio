package com.hoozter.outio

import kotlinx.coroutines.delay

internal class SonosSession(
    private val sonos: SonosController,
    private val rooms: Map<String, Room>,
    private val preferences: PreferencesManager
) {
    fun coordinator(selection: List<String>, preferred: String? = null): String {
        if (preferred in selection && preferred != null) return preferred
        val first = selection.first()
        return sonos.topology(room(first)).groupFor(first)?.coordinator?.takeIf { it in selection } ?: first
    }

    suspend fun configure(selection: List<String>, coordinator: String, journal: Boolean): SonosGroup {
        val target = room(coordinator)
        val selected = selection.toSet()
        move(target, null, journal, onlyIfFollower = true)
        val excluded = group(target).members - selected
        for (id in excluded) move(room(id), null, journal)
        for (id in selection) {
            if (id != coordinator) move(room(id), target, journal)
        }
        return awaitGroup(target, SonosGroup(coordinator, selected))
    }

    fun playback(group: SonosGroup, stream: LiveWavServer) {
        val target = room(group.coordinator)
        val file = requireNotNull(preferences.pending)
        preferences.pending = file.copy(coordinators = file.coordinators + target.id)
        stream.awaitFreshConnection(target.address)
        sonos.stream(target, stream.uri, CAST_STREAM_LABEL)
        try {
            sonos.play(target)
        } catch (_: java.net.SocketTimeoutException) {
            // The coordinator can still be buffering. awaitPlayback checks the final state.
        }
    }

    suspend fun awaitPlayback(coordinator: String, stream: LiveWavServer) {
        val target = room(coordinator)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            if (stream.deliveredTo(target.address) && sonos.isPlaying(target)) return
            delay(300)
        }
        error("${target.name} did not start playing the live stream")
    }

    fun stopOwned(coordinator: String, uri: String) {
        val target = room(coordinator)
        if (sonos.uri(target) == uri && sonos.transportState(target) != "STOPPED") sonos.stop(target)
    }

    fun group(room: Room): SonosGroup =
        sonos.topology(room).groupFor(room.id) ?: error("${room.name} is missing from Sonos group information")

    private suspend fun move(room: Room, target: Room?, journal: Boolean, onlyIfFollower: Boolean = false) {
        val before = group(room)
        if (target == null && (before.members.size == 1 || (onlyIfFollower && before.coordinator == room.id))) return
        if (target?.id == before.coordinator) return
        val after = if (target == null) SonosGroup(room.id, setOf(room.id))
            else group(target).let { it.copy(members = it.members + room.id) }
        if (journal) {
            val current = requireNotNull(preferences.pending)
            preferences.pending = current.copy(changes = current.changes + GroupChange(room.id, before, after))
        }
        if (target == null) sonos.standalone(room) else sonos.join(room, target)
        awaitGroup(room, after)
    }

    private suspend fun awaitGroup(room: Room, expected: SonosGroup): SonosGroup {
        repeat(8) {
            val current = group(room)
            if (current == expected) return current
            delay(200)
        }
        error("Sonos group membership did not update for ${room.name}")
    }

    suspend fun recover() {
        var pending = preferences.pending ?: return
        for (id in pending.coordinators.toList()) {
            try {
                stopOwned(id, pending.uri)
                pending = pending.copy(coordinators = pending.coordinators - id)
                preferences.pending = pending
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                android.util.Log.w("Outio", "Sonos stop remains pending for $id", error)
            }
        }
        if (pending.coordinators.isNotEmpty()) return
        while (pending.changes.isNotEmpty()) {
            val change = pending.changes.last()
            if (!pending.started) rollback(change)
            pending = pending.copy(changes = pending.changes.dropLast(1))
            preferences.pending = pending
        }
        preferences.pending = null
    }

    private suspend fun rollback(change: GroupChange) {
        val moved = room(change.room)
        val topology = sonos.topology(moved)
        val current = topology.groupFor(change.room) ?: error("Waiting for ${moved.name} to reconnect")
        if (current != change.after) return
        if (change.before.coordinator == moved.id) {
            if (change.before.members.size != 1) return
            sonos.standalone(moved)
        } else {
            val original = topology.groupFor(change.before.coordinator)
                ?: error("Waiting for the original group to reconnect")
            if (original != change.before.copy(members = change.before.members - moved.id)) return
            sonos.join(moved, room(original.coordinator))
        }
        awaitGroup(moved, change.before)
    }

    private fun room(id: String) = rooms[id] ?: error("A Sonos room is unavailable. Rescan to reconnect.")
}
