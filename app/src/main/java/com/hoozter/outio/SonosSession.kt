package com.hoozter.outio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal class SonosSession(
    private val sonos: SonosController,
    private val rooms: Map<String, Room>,
    private val preferences: PreferencesManager,
    private val runtime: SonosRestoreRuntime
) {
    fun coordinator(selection: List<String>, preferred: String? = null): String {
        if (preferred in selection && preferred != null) return preferred
        val first = selection.first()
        return sonos.topology(room(first)).groupFor(first)?.coordinator?.takeIf { it in selection } ?: first
    }

    fun rememberBeforeCast(selection: List<String>) {
        val pending = requireNotNull(preferences.pending)
        val previous = pending.restore ?: return
        val topology = sonos.topology(room(selection.first()))
        if (previous.expectedGroups.isNotEmpty()) {
            check(matchesSnapshot(previous, topology)) { "Sonos changed outside outio during the cast" }
        }
        val known = previous.members
        val newRooms = selection.filterNot { it in known }
        val added = newRooms.map { id ->
            topology.groupFor(id) ?: error("A selected Sonos room is missing from group information")
        }.distinct()
        check(added.none { group -> group.members.any { it in known } }) {
            "Sonos groups changed outside outio during the cast"
        }
        val levels = previous.levels.toMutableMap()
        val playback = previous.playback.toMutableMap()
        for (group in added) {
            readRestoreState("read previous playback") { sonos.savePlayback(room(group.coordinator)) }?.let { saved ->
                val snapshot = saved.playback
                playback[group.coordinator] = snapshot
                saved.replay?.let { runtime.remember(pending.uri, group.coordinator, it) }
                runtime.log("captured ${snapshot.kind}, state=${snapshot.state}, " +
                    "track=${snapshot.bookmark.track != null}, position=${snapshot.bookmark.position != null}, " +
                    "track identity=${snapshot.trackIdentity != null}")
            }
            for (id in group.members) {
                readRestoreState {
                    val speaker = room(id)
                    RoomAudio(sonos.volume(speaker), sonos.muted(speaker))
                }?.let { levels[id] = it }
            }
        }
        val snapshot = previous.copy(groups = previous.groups + added, levels = levels, playback = playback,
            selected = previous.selected + selection)
        val bookmarks = snapshot.playback.values.map { it.bookmark }.filter(SonosBookmark::hasDetails)
        if (bookmarks.isNotEmpty()) {
            preferences.sonosBookmarks = (bookmarks + preferences.sonosBookmarks).distinctBy(SonosBookmark::room).take(12)
        }
        preferences.pending = pending.copy(restore = snapshot)
    }

    fun rememberExpectedCast(coordinator: String, streamUri: String) {
        val pending = requireNotNull(preferences.pending)
        val snapshot = pending.restore ?: return
        val expected = readRestoreState {
            val groups = affectedGroups(sonos.topology(room(coordinator)), snapshot.members)
            check(groups.flatMapTo(mutableSetOf()) { it.members } == snapshot.members) {
                "Sonos groups changed outside outio during the cast"
            }
            val sources = groups.associate { group ->
                val source = if (group.coordinator == coordinator) streamUri else sonos.uri(room(group.coordinator))
                group.coordinator to sonosSourceIdentity(source)
            }
            snapshot.copy(expectedGroups = groups, expectedSources = sources)
        }
        preferences.pending = pending.copy(restore = expected ?: snapshot.copy(expectedGroups = emptyList(),
            expectedSources = emptyMap()))
    }

    private fun matchesSnapshot(snapshot: SonosRestoreSnapshot, topology: SonosTopology): Boolean =
        affectedGroups(topology, snapshot.members).toSet() == snapshot.expectedGroups.toSet() &&
            snapshot.expectedSources.all { (id, expected) -> sonosSourceIdentity(sonos.uri(room(id))) == expected }

    private fun affectedGroups(topology: SonosTopology, members: Set<String>) =
        topology.groups.filter { group -> group.members.any { it in members } }

    private fun <T> readRestoreState(stage: String = "read or apply speaker settings", read: () -> T): T? = try {
        read()
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        android.util.Log.w("Outio", "Sonos restore state unavailable (${error.diagnosticType()})")
        runtime.log("$stage failed (${error.diagnosticType()})")
        null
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
            if (stream.serving(target.address) && stream.deliveredTo(target.address) &&
                sonos.transportState(target) in setOf("PLAYING", "TRANSITIONING")) return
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

    suspend fun recover(): SonosRestoreOutcome? {
        var pending = preferences.pending ?: return null
        val snapshot = pending.restore?.takeIf { it.expectedGroups.isNotEmpty() }
        val current = snapshot?.let {
            readRestoreState("check playback ownership") {
                sonos.topology(room(it.expectedGroups.first().coordinator)).takeIf { topology ->
                    matchesSnapshot(it, topology).also { matched ->
                        if (!matched) runtime.log("topology or playback source changed outside outio")
                    }
                }
            }
        }
        val owned = pending.coordinators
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
        if (pending.coordinators.isNotEmpty()) return null
        if (snapshot != null) {
            // Once restoration starts, keep the bookmark but never replay a partially applied restore later.
            preferences.pending = null
            return try {
                if (current != null) {
                    val active = snapshot.expectedSources.filterValues { it == sonosSourceIdentity(pending.uri) }.keys
                    restore(snapshot, affectedGroups(current, snapshot.members), owned + active, pending)
                } else {
                    SonosRestoreOutcome(emptyList(), restoreNotice("Sonos restore skipped", snapshot.playback.values))
                }
            } finally {
                runtime.clear(pending.uri)
            }
        }
        while (pending.changes.isNotEmpty()) {
            val change = pending.changes.last()
            if (!pending.started) rollback(change)
            pending = pending.copy(changes = pending.changes.dropLast(1))
            preferences.pending = pending
        }
        preferences.pending = null
        runtime.clear(pending.uri)
        val incomplete = pending.restore
        return if (pending.started && incomplete != null) {
            SonosRestoreOutcome(emptyList(), restoreNotice("Sonos restore skipped", incomplete.playback.values))
        } else null
    }

    private suspend fun restore(
        snapshot: SonosRestoreSnapshot, current: List<SonosGroup>, owned: Set<String>, pending: PendingCast
    ): SonosRestoreOutcome {
        val mutations = planSonosGroupRestore(snapshot.groups, current)
        val groupsRestored = try {
            for ((id, coordinator) in mutations) move(room(id), coordinator?.let(::room), journal = false)
            val topology = sonos.topology(room(snapshot.groups.first().coordinator))
            affectedGroups(topology, snapshot.members).toSet() == snapshot.groups.toSet()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            android.util.Log.w("Outio", "Could not restore Sonos groups (${error.diagnosticType()})")
            false
        }
        if (!groupsRestored) {
            runtime.log("group membership did not return to its saved state")
            return SonosRestoreOutcome(emptyList(), restoreNotice("Sonos groups weren’t restored", snapshot.playback.values))
        }
        val unsafeLevels = (snapshot.selected - snapshot.levels.keys).toMutableSet()
        for ((id, audio) in snapshot.levels) {
            if (id !in snapshot.selected) continue
            val speaker = room(id)
            val muted = readRestoreState { sonos.muted(speaker) }
            val volume = readRestoreState { sonos.volume(speaker) }
            // Restore levels before playback, muting first when the original room was muted.
            val mutePrepared = !audio.muted || muted == true || readRestoreState { sonos.setMuted(speaker, true) } != null
            val volumeRestored = volume == audio.volume || readRestoreState { sonos.setVolume(speaker, audio.volume) } != null
            val muteRestored = audio.muted || muted == false ||
                (volumeRestored && readRestoreState { sonos.setMuted(speaker, false) } != null)
            if (!mutePrepared || !volumeRestored || !muteRestored) unsafeLevels += id
        }
        val displaced = owned + pending.changes.map(GroupChange::room)
        val failed = mutableListOf<SonosSavedPlayback>()
        var playbackRestored = true
        for (group in snapshot.groups.filter { it.coordinator in displaced }) {
            val speaker = room(group.coordinator)
            val saved = snapshot.playback[group.coordinator]
            if (saved == null) {
                runtime.log("no saved playback state")
                playbackRestored = false
            } else if (!restorePlayback(speaker, saved, snapshot.expectedSources.values,
                    runtime.source(pending.uri, group.coordinator), resume = group.members.none { it in unsafeLevels })) {
                failed += saved
                playbackRestored = false
            }
        }
        val message = when {
            !playbackRestored -> restoreNotice("Sonos playback wasn’t restored", failed)
            unsafeLevels.isNotEmpty() -> restoreNotice("Sonos volume wasn’t restored", emptyList())
            else -> null
        }
        return SonosRestoreOutcome(snapshot.groups, message)
    }

    private fun restoreNotice(text: String, playback: Collection<SonosSavedPlayback>) =
        SonosRestoreNotice(text, playback.map { it.bookmark }.filter(SonosBookmark::hasDetails))

    private suspend fun restorePlayback(
        room: Room, saved: SonosSavedPlayback, expectedSources: Collection<String>,
        replay: SonosReplaySource?, resume: Boolean
    ): Boolean {
        fun skipped(reason: String): Boolean {
            runtime.log("${saved.kind}: $reason")
            return false
        }
        if (saved.kind == SonosSourceKind.EMPTY || saved.source == sonosSourceIdentity("")) return true
        if (saved.kind == SonosSourceKind.CLOUD_QUEUE) return skipped("previous cloud queue cannot be reattached")
        if (saved.kind == SonosSourceKind.UNKNOWN) return skipped("previous source cannot be reopened safely")
        if (saved.state !in setOf("PLAYING", "PAUSED_PLAYBACK", "STOPPED")) return skipped("no stable playback state")
        val queue = saved.kind == SonosSourceKind.LOCAL_QUEUE
        val radio = saved.kind == SonosSourceKind.RADIO
        val source = if (queue) SonosReplaySource("x-rincon-queue:${room.id}#0", "") else replay
        if (source == null || sonosSourceIdentity(source.uri) != saved.source) return skipped("saved source is unavailable")
        val track = saved.bookmark.track
        val time = saved.bookmark.position
        if (!radio && (time == null || saved.trackIdentity == null || queue && track == null)) {
            return skipped("no usable track or seek position")
        }
        val canRestore = readRestoreState("verify source before reopening") {
            val current = sonos.uri(room)
            val identity = sonosSourceIdentity(current)
            current.isBlank() || identity == saved.source || identity in expectedSources
        }
        if (canRestore != true) return skipped("another source is active or could not be checked")
        if (readRestoreState("reopen ${saved.kind}") { sonos.setUri(room, source.uri, source.metadata) } == null) return false
        if (queue && readRestoreState("seek to saved track") { sonos.seek(room, "TRACK_NR", track.toString()) } == null) return false
        if (!radio) {
            var matches = false
            for (attempt in 0..3) {
                val currentTrack = readRestoreState("read track after seeking") { sonos.trackIdentity(sonos.position(room)) }
                if (currentTrack == saved.trackIdentity) {
                    matches = true
                    break
                }
                if (attempt < 3) delay(150)
            }
            if (!matches) return skipped("track identity did not match after seeking")
            if (time != null && time.any { it in '1'..'9' } &&
                readRestoreState("seek to saved time") { sonos.seek(room, "REL_TIME", time) } == null) return false
        }
        if (saved.state == "PLAYING") {
            if (!resume) return skipped("saved volume or mute state could not be restored")
            if (readRestoreState("resume playback") { sonos.play(room) } == null) return false
        }
        runtime.log("${saved.kind}: restored, previous state=${saved.state}")
        return true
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
