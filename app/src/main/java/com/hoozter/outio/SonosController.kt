package com.hoozter.outio

import org.w3c.dom.Element
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI

data class SonosMember(val room: Room, val descriptionPath: String)

data class SonosTopology(val groups: List<SonosGroup>, val members: Map<String, SonosMember>) {
    fun groupFor(id: String) = groups.firstOrNull { id in it.members }
}

class SonosController(private val link: WifiLink) {
    private val http = LocalHttp(link)

    fun describe(address: Inet4Address, path: String): Room {
        val root = xml(http.request(endpoint(address, path)))
        val device = root.elements("device").first()
        val id = device.value("UDN").removePrefix("uuid:")
        val model = device.value("modelName")
        require(id.startsWith("RINCON_") && "bridge" !in model.lowercase())
        return Room(id, device.value("roomName").ifBlank { device.value("friendlyName") }, model, address)
    }

    fun topology(room: Room): SonosTopology {
        val root = xml(soap(room, "ZoneGroupTopology", "GetZoneGroupState").value("ZoneGroupState"))
        val members = mutableMapOf<String, SonosMember>()
        val groups = root.elements("ZoneGroup").mapNotNull { group ->
            val ids = group.elements("ZoneGroupMember").filter {
                it.parentNode == group && it.getAttribute("Invisible") != "1" &&
                    it.getAttribute("IsZoneBridge") != "1"
            }.mapNotNull { member ->
                val id = member.getAttribute("UUID").takeIf { it.startsWith("RINCON_") } ?: return@mapNotNull null
                val location = runCatching { URI(member.getAttribute("Location")) }.getOrNull()
                val host = location?.host
                if (host != null && IPV4.matches(host)) {
                    val address = InetAddress.getByName(host)
                    if (address is Inet4Address && link.permits(address) && location.isSonosDescription()) {
                        val name = member.getAttribute("ZoneName")
                        val stereoPair = isSonosStereoPair(id, member.getAttribute("ChannelMapSet"))
                        members[id] = SonosMember(Room(id, name, "", address, stereoPair = stereoPair), location.rawPath)
                    }
                }
                id
            }.toSet()
            val coordinator = group.getAttribute("Coordinator")
            if (coordinator in ids) SonosGroup(coordinator, ids) else null
        }
        return SonosTopology(groups, members)
    }

    fun standalone(room: Room) = transport(room, "BecomeCoordinatorOfStandaloneGroup")

    fun join(room: Room, coordinator: Room) = setUri(room, "x-rincon:${coordinator.id}")
    fun stream(room: Room, uri: String, title: String) = setUri(room, uri,
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="-1" parentID="-1" restricted="true"><dc:title>${escape(title)}</dc:title><upnp:class>object.item.audioItem.audioBroadcast</upnp:class></item></DIDL-Lite>""")

    internal fun setUri(room: Room, uri: String, metadata: String = "") =
        transport(room, "SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to metadata)

    fun play(room: Room) = transport(room, "Play", "Speed" to "1")
    fun stop(room: Room) = transport(room, "Stop")
    fun transportState(room: Room) = transport(room, "GetTransportInfo").value("CurrentTransportState")
    fun isPlaying(room: Room) = transportState(room) == "PLAYING"
    fun media(room: Room) = transport(room, "GetMediaInfo")
    fun uri(room: Room) = media(room).value("CurrentURI")
    fun position(room: Room) = transport(room, "GetPositionInfo")

    internal fun savePlayback(room: Room): SonosPlaybackCapture {
        val media = media(room)
        val source = media.value("CurrentURI")
        val state = transportState(room).takeIf {
            it in setOf("PLAYING", "PAUSED_PLAYBACK", "STOPPED", "TRANSITIONING", "NO_MEDIA_PRESENT")
        } ?: "UNKNOWN"
        val position = position(room)
        val metadata = listOf(position.value("TrackMetaData"), media.value("CurrentURIMetaData"))
            .firstNotNullOfOrNull { text ->
                if (text.startsWith('<')) runCatching { xml(text) }.getOrNull() else null
            }
        val bookmark = SonosBookmark(room.name, metadata?.value("album").orEmpty().take(240),
            metadata?.value("title").orEmpty().take(240),
            position.value("Track").toIntOrNull()?.takeIf { it > 0 },
            sonosPosition(position.value("RelTime")))
        val kind = sonosSourceKind(source, room.id, sonosPosition(position.value("TrackDuration")))
        val playback = SonosSavedPlayback(bookmark, sonosSourceIdentity(source), trackIdentity(position), state, kind)
        val sourceMetadata = media.value("CurrentURIMetaData")
        val replay = if (kind in setOf(SonosSourceKind.DIRECT_TRACK, SonosSourceKind.RADIO) &&
            source.length <= 8_192 && sourceMetadata.length <= 65_536) {
            SonosReplaySource(source, sourceMetadata.takeIf { it.startsWith('<') }.orEmpty())
        } else null
        return SonosPlaybackCapture(playback, replay)
    }

    fun trackIdentity(position: Element): String? =
        position.value("TrackURI").takeIf { it.isNotBlank() && it != "NOT_IMPLEMENTED" }?.let(::sonosSourceIdentity)

    fun seek(room: Room, unit: String, target: String) =
        transport(room, "Seek", "Unit" to unit, "Target" to target)

    fun volume(room: Room) = rendering(room, "GetVolume").value("CurrentVolume").toInt()
    fun muted(room: Room) = rendering(room, "GetMute").value("CurrentMute").let { it == "1" || it == "true" }
    fun setVolume(room: Room, value: Int) = rendering(room, "SetVolume", "DesiredVolume" to value.coerceIn(0, 100).toString())
    fun setMuted(room: Room, value: Boolean) = rendering(room, "SetMute", "DesiredMute" to if (value) "1" else "0")

    private fun transport(room: Room, action: String, vararg args: Pair<String, String>) =
        soap(room, "AVTransport", action, "InstanceID" to "0", *args)

    private fun rendering(room: Room, action: String, vararg args: Pair<String, String>) =
        soap(room, "RenderingControl", action, "InstanceID" to "0", "Channel" to "Master", *args)

    private fun soap(room: Room, service: String, action: String, vararg args: Pair<String, String>): org.w3c.dom.Element {
        val type = "urn:schemas-upnp-org:service:$service:1"
        val prefix = if (service == "ZoneGroupTopology") "" else "/MediaRenderer"
        return http.soap(endpoint(room.address, "$prefix/$service/Control"), type, action, *args)
    }

    private fun endpoint(address: Inet4Address, path: String) =
        URI("http://${address.hostAddress}:1400$path")

    companion object {
        private val IPV4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")

    }
}

internal fun isSonosStereoPair(room: String, channelMap: String): Boolean {
    val channels = channelMap.split(';').mapNotNull { entry ->
        val (id, mapping) = entry.split(':', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        if (!id.startsWith("RINCON_")) return@mapNotNull null
        id to mapping.split(',').toSet().singleOrNull()
    }.toMap()
    return channels[room] in setOf("LF", "RF") &&
        channels.values.count { it == "LF" } == 1 && channels.values.count { it == "RF" } == 1
}
