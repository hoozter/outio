package com.hoozter.outio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import org.w3c.dom.Element
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

data class Room(val id: String, val name: String, val model: String, val address: Inet4Address,
                val routes: Map<CastProtocol, ReceiverRoute> = mapOf(CastProtocol.Sonos to ReceiverRoute.Sonos),
                val stereoPair: Boolean = false)
data class SonosGroup(val coordinator: String, val members: Set<String>)
data class Topology(val groups: List<SonosGroup>) {
    fun groupFor(id: String) = groups.firstOrNull { id in it.members }

    fun updatedBy(fresh: List<SonosGroup>): Topology {
        val knownIds = fresh.flatMapTo(mutableSetOf()) { it.members }
        return Topology(groups.filter { known -> known.members.none { it in knownIds } } + fresh)
    }
}
internal data class Discovery(val rooms: List<Room>, val topology: Topology, val dlna: List<ReceiverEndpoint>)

class WifiLink(
    val network: Network,
    val address: Inet4Address,
    private val isOnLink: (InetAddress) -> Boolean
) {
    fun permits(peer: InetAddress) =
        peer is Inet4Address && peer != address && !peer.isAnyLocalAddress &&
            !peer.isLoopbackAddress && !peer.isMulticastAddress && isOnLink(peer)

    companion object {
        val request: NetworkRequest
            get() = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()

        fun current(manager: ConnectivityManager): WifiLink? {
            @Suppress("DEPRECATION")
            return manager.allNetworks.mapNotNull { from(manager, it) }.firstOrNull()
        }

        fun from(manager: ConnectivityManager, network: Network): WifiLink? {
            if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                return null
            }
            val links = manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            val local = links.firstOrNull { it.address is Inet4Address } ?: return null
            val address = local.address as Inet4Address
            val bits = local.prefixLength
            val mask = if (bits == 0) 0 else -1 shl (32 - bits)
            val prefix = address.toInt() and mask
            return WifiLink(network, address) { candidate ->
                candidate is Inet4Address && (candidate.toInt() and mask) == prefix
            }
        }
    }
}

internal class SonosDiscovery(context: Context) {
    private val wifi = context.getSystemService(WifiManager::class.java)

    fun scan(link: WifiLink): Discovery {
        val lock = wifi.createMulticastLock("Outio discovery")
        val locations = linkedMapOf<Inet4Address, String>()
        val renderers = linkedMapOf<Inet4Address, URI>()
        val sonosType = "urn:schemas-upnp-org:device:ZonePlayer:1"
        val rendererType = "urn:schemas-upnp-org:device:MediaRenderer:1"
        lock.acquire()
        try {
            MulticastSocket(null).use { socket ->
                link.network.bindSocket(socket)
                socket.bind(InetSocketAddress(link.address, 0))
                socket.soTimeout = 240
                val multicast = InetAddress.getByName("239.255.255.250")
                val requests = listOf(sonosType, rendererType).map { type ->
                    val request = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $type\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    DatagramPacket(request, request.size, multicast, 1900)
                }
                val started = System.nanoTime()
                val deadline = started + 2_650_000_000L
                val bytes = ByteArray(4096)
                var probes = 0
                while (System.nanoTime() < deadline) {
                    if (probes < 3 && System.nanoTime() - started >= probes * 650_000_000L) {
                        requests.forEach(socket::send)
                        probes++
                    }
                    val response = DatagramPacket(bytes, bytes.size)
                    try {
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val address = response.address as? Inet4Address ?: continue
                    if (!link.permits(address)) continue
                    val fields = String(bytes, 0, response.length, Charsets.US_ASCII).lineSequence()
                        .drop(1).filter { ':' in it }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val uri = runCatching { URI(fields.getValue("location")) }.getOrNull() ?: continue
                    if (!uri.isLocalDescription(address)) continue
                    when (fields["st"]) {
                        sonosType -> if (uri.isSonosDescription()) locations[address] = uri.rawPath
                        rendererType -> renderers[address] = uri
                        // Some Sonos firmware and older receivers omit ST in their unicast response.
                        null -> if (uri.isSonosDescription()) locations[address] = uri.rawPath
                    }

                }
            }
        } finally {
            lock.release()
        }
        val controller = SonosController(link)
        val described = locations.mapNotNull { (address, path) ->
            runCatching { controller.describe(address, path) }.getOrNull()
        }.associateBy(Room::id).toMutableMap()
        val groups = mutableListOf<SonosGroup>()
        val covered = mutableSetOf<String>()
        for (room in described.values.toList()) {
            if (room.id in covered) continue
            val topology = runCatching { controller.topology(room) }.getOrNull() ?: continue
            val newGroups = topology.groups.filter { group -> group.members.none { it in covered } }
            groups += newGroups
            newGroups.flatMapTo(covered) { it.members }
            for ((id, member) in topology.members) {
                if (id !in covered) continue
                val existing = described[id]
                if (existing != null) {
                    described[id] = existing.copy(stereoPair = member.room.stereoPair)
                    continue
                }
                // A visible group member can be known to Sonos even if its own SSDP or description fails.
                val detail = runCatching {
                    controller.describe(member.room.address, member.descriptionPath)
                }.getOrNull()
                if (detail != null && detail.id != id) continue
                val room = detail ?: member.room
                if (room.name.isNotBlank()) described[id] = room.copy(stereoPair = member.room.stereoPair)
            }
        }
        val dlna = DlnaControl(link)
        val endpoints = renderers.mapNotNull { (address, endpoint) ->
            runCatching { dlna.describe(address, endpoint) }.getOrNull()
        }
        if (described.isNotEmpty() && groups.isEmpty() && endpoints.isEmpty()) {
            error("Sonos group information is unavailable")
        }
        return Discovery(described.values.filter { it.id in covered }, Topology(groups), endpoints)
    }
}

internal fun URI.isSonosDescription() = scheme == "http" && port == 1400 &&
    userInfo == null && fragment == null && rawPath?.startsWith("/") == true

private fun Inet4Address.toInt() = address.fold(0) { number, byte ->
    (number shl 8) or (byte.toInt() and 0xff)
}

internal fun xml(text: String): Element {
    require(!text.contains("<!DOCTYPE", ignoreCase = true))
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }
    return factory.newDocumentBuilder().parse(text.byteInputStream()).documentElement
}

internal fun Element.elements(name: String): List<Element> {
    val nodes = getElementsByTagNameNS("*", name)
    return (0 until nodes.length).map { nodes.item(it) as Element }
}

internal fun Element.value(name: String) = elements(name).firstOrNull()?.textContent.orEmpty()
