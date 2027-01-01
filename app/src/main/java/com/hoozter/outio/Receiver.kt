package com.hoozter.outio

import com.hoozter.outio.airplay.AirPlayFeatures
import java.net.Inet4Address
import java.net.URI

internal const val CAST_STREAM_LABEL = "Outio · Playing audio"

enum class CastProtocol(val label: String) {
    Sonos("Sonos"), AirPlay("AirPlay"), GoogleCast("Google Cast"), Dlna("DLNA")
}

sealed interface ReceiverRoute {
    data object Sonos : ReceiverRoute
    data class AirPlay(val port: Int, val features: AirPlayFeatures) : ReceiverRoute
    data class GoogleCast(val deviceId: String) : ReceiverRoute
    data class Dlna(val transport: Service, val rendering: Service?, val connection: Service?) : ReceiverRoute {
        data class Service(val type: String, val url: URI)
    }
}

internal data class ReceiverEndpoint(val address: Inet4Address, val id: String, val name: String,
                                     val model: String, val protocol: CastProtocol, val route: ReceiverRoute)

internal fun mergeReceivers(sonos: List<Room>, endpoints: List<ReceiverEndpoint>): List<Room> {
    val rooms = sonos.toMutableList()
    for (endpoint in endpoints.distinctBy { it.protocol to it.id }) {
        val matches = rooms.indices.filter { rooms[it].address == endpoint.address }
        val index = matches.singleOrNull()?.takeIf { endpoint.protocol !in rooms[it].routes }
        if (index == null) {
            rooms += Room(endpoint.id, endpoint.name, endpoint.model, endpoint.address,
                mapOf(endpoint.protocol to endpoint.route))
        } else {
            val existing = rooms[index]
            rooms[index] = existing.copy(routes = existing.routes + (endpoint.protocol to endpoint.route))
        }
    }
    return rooms.sortedBy { it.name.lowercase() }
}
