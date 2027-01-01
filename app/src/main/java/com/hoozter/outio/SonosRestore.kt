package com.hoozter.outio

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal data class SonosBookmark(
    val room: String, val book: String, val title: String, val track: Int?, val position: String?
) {
    val hasDetails get() = book.isNotBlank() || title.isNotBlank() || track != null

    fun encode(): JSONObject = JSONObject().put("room", room).put("book", book).put("title", title)
        .put("track", track).put("position", position)

    companion object {
        fun decode(json: JSONObject) = SonosBookmark(json.getString("room"), json.optString("book"),
            json.optString("title"), json.optInt("track").takeIf { it > 0 },
            json.optString("position").takeIf(String::isNotBlank))
    }
}

internal data class SonosSavedPlayback(
    val bookmark: SonosBookmark,
    val source: String,
    val trackIdentity: String?,
    val state: String,
    val kind: SonosSourceKind
) {
    fun encode(): JSONObject = JSONObject().put("bookmark", bookmark.encode()).put("source", source)
        .put("trackIdentity", trackIdentity).put("state", state).put("kind", kind.name)

    companion object {
        fun decode(json: JSONObject) = SonosSavedPlayback(SonosBookmark.decode(json.getJSONObject("bookmark")),
            json.getString("source"), json.optString("trackIdentity").takeIf(String::isNotBlank),
            json.getString("state"), SonosSourceKind.entries.firstOrNull { it.name == json.optString("kind") }
                ?: if (json.optBoolean("localQueue")) SonosSourceKind.LOCAL_QUEUE else SonosSourceKind.UNKNOWN)
    }
}

internal enum class SonosSourceKind { EMPTY, LOCAL_QUEUE, CLOUD_QUEUE, DIRECT_TRACK, RADIO, UNKNOWN }

internal data class SonosReplaySource(val uri: String, val metadata: String)
internal data class SonosPlaybackCapture(val playback: SonosSavedPlayback, val replay: SonosReplaySource?)

// Keep replay URLs and their metadata in memory, separate from saved bookmarks and diagnostics.
internal class SonosRestoreRuntime(private val diagnostic: (String) -> Unit) {
    private var castUri: String? = null
    private val sources = mutableMapOf<String, SonosReplaySource>()

    fun remember(cast: String, room: String, source: SonosReplaySource) {
        if (castUri != cast) {
            sources.clear()
            castUri = cast
        }
        sources[room] = source
    }

    fun source(cast: String, room: String) = sources[room].takeIf { cast == castUri }

    fun clear(cast: String) {
        if (castUri != cast) return
        castUri = null
        sources.clear()
    }

    fun log(event: String) = diagnostic("Sonos restore: $event")
}
internal data class SonosRestoreSnapshot(
    val groups: List<SonosGroup> = emptyList(),
    val levels: Map<String, RoomAudio> = emptyMap(),
    val playback: Map<String, SonosSavedPlayback> = emptyMap(),
    val selected: Set<String> = emptySet(),
    val expectedGroups: List<SonosGroup> = emptyList(),
    val expectedSources: Map<String, String> = emptyMap()
) {
    val members get() = groups.flatMapTo(mutableSetOf()) { it.members }

    fun encode(): JSONObject = JSONObject()
        .put("groups", JSONArray(groups.map(SonosGroup::toJson)))
        .put("levels", JSONObject(levels.mapValues { (_, audio) ->
            JSONObject().put("volume", audio.volume).put("muted", audio.muted)
        }))
        .put("playback", JSONObject(playback.mapValues { it.value.encode() }))
        .put("selected", JSONArray(selected))
        .put("expectedGroups", JSONArray(expectedGroups.map(SonosGroup::toJson)))
        .put("expectedSources", JSONObject(expectedSources))

    companion object {
        fun decode(json: JSONObject): SonosRestoreSnapshot {
            val levels = json.getJSONObject("levels")
            val sources = json.getJSONObject("expectedSources")
            val playback = json.getJSONObject("playback")
            return SonosRestoreSnapshot(
                json.getJSONArray("groups").groups(),
                levels.keys().asSequence().associateWith { key ->
                    val audio = levels.getJSONObject(key)
                    RoomAudio(audio.getInt("volume"), audio.getBoolean("muted"))
                },
                playback.keys().asSequence().associateWith { SonosSavedPlayback.decode(playback.getJSONObject(it)) },
                json.getJSONArray("selected").strings().toSet(),
                json.getJSONArray("expectedGroups").groups(),
                sources.keys().asSequence().associateWith(sources::getString)
            )
        }
    }
}

internal data class SonosGroupMove(val room: String, val coordinator: String?)
internal data class SonosRestoreNotice(val text: String, val bookmarks: List<SonosBookmark>)
internal data class SonosRestoreOutcome(val groups: List<SonosGroup>, val notice: SonosRestoreNotice?)

internal fun planSonosGroupRestore(original: List<SonosGroup>, current: List<SonosGroup>): List<SonosGroupMove> {
    val desired = original.flatMap { group -> group.members.map { it to group.coordinator } }.toMap()
    val actual = current.flatMap { group -> group.members.map { it to group.coordinator } }.toMap()
    require(desired.keys == actual.keys) { "Sonos rooms changed during the cast" }
    require(current.all { it.coordinator in it.members } && original.all { it.coordinator in it.members })
    val detach = actual.filter { (member, coordinator) -> member != coordinator && desired[member] != coordinator }
    val join = desired.filter { (member, coordinator) -> member != coordinator && actual[member] != coordinator }
    return detach.keys.map { SonosGroupMove(it, null) } +
        join.map { (room, coordinator) -> SonosGroupMove(room, coordinator) }
}

internal fun sonosSourceIdentity(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun isLocalSonosQueue(uri: String, coordinator: String) = uri == "x-rincon-queue:$coordinator#0"

internal fun sonosSourceKind(uri: String, coordinator: String, duration: String?): SonosSourceKind = when {
    uri.isBlank() -> SonosSourceKind.EMPTY
    isLocalSonosQueue(uri, coordinator) -> SonosSourceKind.LOCAL_QUEUE
    uri.matches(Regex("""x-rincon-queue:[^#]+#[1-9]\d*""")) -> SonosSourceKind.CLOUD_QUEUE
    uri.startsWith("x-sonosapi-stream:") || uri.startsWith("x-rincon-mp3radio:") -> SonosSourceKind.RADIO
    uri.startsWith("x-file-cifs:") -> SonosSourceKind.DIRECT_TRACK
    (uri.startsWith("http://") || uri.startsWith("https://")) &&
        duration?.any { it in '1'..'9' } == true -> SonosSourceKind.DIRECT_TRACK
    else -> SonosSourceKind.UNKNOWN
}

internal fun sonosPosition(value: String): String? =
    value.takeIf { it.matches(Regex("""\d{1,3}:[0-5]\d:[0-5]\d""")) }?.padStart(8, '0')

internal fun SonosGroup.toJson() = JSONObject().put("coordinator", coordinator).put("members", JSONArray(members))

internal fun JSONObject.toSonosGroup() = SonosGroup(getString("coordinator"), getJSONArray("members").strings().toSet())

internal fun JSONArray.groups() = (0 until length()).map { getJSONObject(it).toSonosGroup() }
