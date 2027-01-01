package com.hoozter.outio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class PhoneMute(val priorVolume: Int, val mutedVolume: Int?, val restoreIndex: Boolean = false,
                              val originallyMuted: Boolean = false)
internal data class GroupChange(val room: String, val before: SonosGroup, val after: SonosGroup)
internal data class PendingCast(
    val uri: String,
    val coordinators: Set<String> = emptySet(),
    val changes: List<GroupChange> = emptyList(),
    val started: Boolean = false,
    val restore: SonosRestoreSnapshot? = null
)

internal class PreferencesManager(context: Context) {
    private val prefs = context.getSharedPreferences("outio", Context.MODE_PRIVATE)

    var profile: StreamProfile
        get() = prefs.getString("streamProfile", null)?.let { saved ->
            StreamProfile.entries.firstOrNull { it.name == saved }
        } ?: StreamProfile.Sonos
        set(value) { prefs.edit().putString("streamProfile", value.name).apply() }

    fun benchmarkFor(id: String): BenchmarkReport? =
        prefs.getString("benchmark/$id", null)?.let(BenchmarkReport::decode)
            ?: prefs.getString("benchmark", null)?.let(BenchmarkReport::decode)?.takeIf { it.receiver == id }

    fun saveBenchmark(report: BenchmarkReport) {
        check(prefs.edit().putString("benchmark/${report.receiver}", report.encode()).commit()) {
            "Could not save benchmark"
        }
    }

    var selection: List<String>?
        get() = prefs.getString("rooms", null)?.let { JSONArray(it).strings() }
        set(value) { prefs.edit().putString("rooms", value?.let { JSONArray(it).toString() }).apply() }

    var mutePhone: Boolean
        get() = prefs.getBoolean("mutePhone", true)
        set(value) { prefs.edit().putBoolean("mutePhone", value).apply() }

    var restoreSonos: Boolean
        get() = prefs.getBoolean("restoreSonos", true)
        set(value) { prefs.edit().putBoolean("restoreSonos", value).apply() }

    var sonosBookmarks: List<SonosBookmark>
        get() {
            val saved = JSONArray(prefs.getString("sonosBookmarks", "[]"))
            return (0 until saved.length()).map { SonosBookmark.decode(saved.getJSONObject(it)) }
        }
        set(value) {
            check(prefs.edit().putString("sonosBookmarks", JSONArray(value.map(SonosBookmark::encode)).toString()).commit()) {
                "Could not save Sonos bookmarks"
            }
        }

    var tones: ToneProfiles
        get() {
            val saved = JSONObject(prefs.getString("toneProfiles", "{}") ?: "{}")
            val rooms = saved.optJSONObject("rooms") ?: JSONObject()
            val baseline = ToneSettings(prefs.getBoolean("toneEnabled", false), prefs.getInt("toneBass", 0),
                prefs.getInt("toneMid", 0), prefs.getInt("toneTreble", 0))
            return ToneProfiles(baseline, saved.optJSONObject("group")?.let(::tone),
                rooms.keys().asSequence().associateWith { tone(rooms.getJSONObject(it)) })
        }
        set(value) {
            val saved = JSONObject().put("group", value.group?.let(::tone))
                .put("rooms", JSONObject(value.rooms.mapValues { tone(it.value) }))
            prefs.edit().putString("toneProfiles", saved.toString()).apply()
        }

    private fun tone(json: JSONObject) = ToneSettings(json.getBoolean("enabled"), json.getInt("bass"),
        json.getInt("mid"), json.getInt("treble"))

    private fun tone(settings: ToneSettings) = JSONObject().put("enabled", settings.enabled)
        .put("bass", settings.bass).put("mid", settings.mid).put("treble", settings.treble)

    var balances: Map<String, Int>
        get() {
            val saved = JSONObject(prefs.getString("stereoBalances", "{}") ?: "{}")
            return saved.keys().asSequence().associateWith { saved.getInt(it) }
        }
        set(value) { prefs.edit().putString("stereoBalances", JSONObject(value).toString()).apply() }

    var phoneMute: PhoneMute?
        get() = prefs.getString("phoneMuteState", null)?.let {
            val json = JSONObject(it)
            PhoneMute(json.getInt("prior"), if (json.has("muted")) json.getInt("muted") else null,
                json.optBoolean("restoreIndex"), json.optBoolean("originallyMuted"))
        }
        set(value) {
            val json = value?.let { JSONObject().put("prior", it.priorVolume).put("muted", it.mutedVolume)
                .put("restoreIndex", it.restoreIndex).put("originallyMuted", it.originallyMuted) }
            check(prefs.edit().putString("phoneMuteState", json?.toString()).commit()) { "Could not save phone volume state" }
        }

    var pending: PendingCast?
        get() = prefs.getString("pendingCast", null)?.let { encoded ->
            val json = JSONObject(encoded)
            val changes = json.getJSONArray("changes")
            PendingCast(json.getString("uri"), json.getJSONArray("coordinators").strings().toSet(),
                (0 until changes.length()).map {
                    val change = changes.getJSONObject(it)
                    GroupChange(change.getString("room"), change.getJSONObject("before").toSonosGroup(),
                        change.getJSONObject("after").toSonosGroup())
                }, json.getBoolean("started"), json.optJSONObject("restore")?.let(SonosRestoreSnapshot::decode))
        }
        set(value) {
            val json = value?.let { cast ->
                JSONObject().put("uri", cast.uri).put("coordinators", JSONArray(cast.coordinators))
                    .put("started", cast.started).put("changes", JSONArray(cast.changes.map {
                        JSONObject().put("room", it.room).put("before", it.before.toJson()).put("after", it.after.toJson())
                    })).put("restore", cast.restore?.encode())
            }
            check(prefs.edit().putString("pendingCast", json?.toString()).commit()) { "Could not save Sonos session state" }
        }

}

internal fun JSONArray.strings() = (0 until length()).map(::getString)
