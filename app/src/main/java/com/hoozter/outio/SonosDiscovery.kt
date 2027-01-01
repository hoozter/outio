package com.hoozter.outio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import org.w3c.dom.Element
import java.io.IOException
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
internal enum class SonosDiscoveryIssue(val message: String) {
    DetailsUnavailable("Sonos responded, but outio couldn’t read the speaker information."),
    GroupsUnavailable("Sonos responded, but outio couldn’t read its speaker groups."),
    TimedOut("Found Sonos, but the speaker didn’t respond in time.")
}

internal data class Discovery(
    val rooms: List<Room>, val topology: Topology, val dlna: List<ReceiverEndpoint>,
    val sonosIssue: SonosDiscoveryIssue? = null
) {
    fun retryMissingSonos(rescan: () -> Discovery): Discovery {
        if (rooms.isNotEmpty()) return this
        val retry = rescan()
        return retry.copy(
            dlna = dlna,
            sonosIssue = if (retry.rooms.isEmpty()) retry.sonosIssue ?: sonosIssue else null
        )
    }
}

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

    fun scan(link: WifiLink, retrySonos: Boolean, trace: DiagnosticTrace): Discovery {
        val first = scanOnce(link, includeDlna = true, trace)
        if (!retrySonos) return first
        return first.retryMissingSonos {
            Log.d("Outio", "Sonos discovery found no rooms on the first scan. Retrying once.")
            trace.record("No Sonos rooms on the first pass. Retrying.")
            try {
                scanOnce(link, includeDlna = false, trace)
            } catch (error: IOException) {
                Log.w("Outio", "Sonos discovery retry failed (${error.javaClass.simpleName})")
                trace.record("Sonos retry failed: ${error.diagnosticType()}")
                first
            }
        }
    }

    private fun scanOnce(link: WifiLink, includeDlna: Boolean, trace: DiagnosticTrace): Discovery {
        val lock = wifi.createMulticastLock("Outio discovery")
        val locations = linkedMapOf<Inet4Address, String>()
        val renderers = linkedMapOf<Inet4Address, URI>()
        val sonosType = "urn:schemas-upnp-org:device:ZonePlayer:1"
        val rendererType = "urn:schemas-upnp-org:device:MediaRenderer:1"
        var responses = 0
        val replyDetails = mutableSetOf<Pair<InetAddress, String>>()
        fun noteReply(address: InetAddress, result: String) {
            if (replyDetails.size < 60 && replyDetails.add(address to result)) {
                trace.record("SSDP reply from ${address.hostAddress}: $result")
            }
        }
        lock.acquire()
        try {
            MulticastSocket(null).use { socket ->
                link.network.bindSocket(socket)
                socket.bind(InetSocketAddress(link.address, 0))
                socket.soTimeout = 240
                val multicast = InetAddress.getByName("239.255.255.250")
                val types = if (includeDlna) listOf(sonosType, rendererType) else listOf(sonosType)
                val requests = types.map { type ->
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
                        trace.record("SSDP query $probes/3 (${if (includeDlna) "Sonos and DLNA" else "Sonos"})")
                    }
                    val response = DatagramPacket(bytes, bytes.size)
                    try {
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    responses++
                    val address = response.address
                    if (address !is Inet4Address || !link.permits(address)) {
                        noteReply(address, "rejected because the address is outside the permitted Wi-Fi link")
                        continue
                    }
                    val fields = String(bytes, 0, response.length, Charsets.US_ASCII).lineSequence()
                        .drop(1).filter { ':' in it }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val uri = fields["location"]?.let { runCatching { URI(it) }.getOrNull() }
                    if (uri == null || !uri.isLocalDescription(address)) {
                        noteReply(address, "rejected because the description URL is missing, invalid, or differs from the reply address")
                        continue
                    }
                    when (fields["st"]) {
                        // Some Sonos firmware and older receivers omit ST in their unicast response.
                        sonosType, null -> if (uri.isSonosDescription()) {
                            locations[address] = uri.rawPath
                            noteReply(address, "accepted as Sonos")
                        } else {
                            noteReply(address, "rejected because the description does not use the Sonos port")
                        }
                        rendererType -> if (includeDlna) {
                            renderers[address] = uri
                            noteReply(address, "accepted as DLNA")
                        }
                        else -> noteReply(address, "ignored because the device type did not match the query")
                    }

                }
            }
        } finally {
            lock.release()
        }
        var timedOut = false
        fun <T> readDescription(stage: String, address: InetAddress, request: () -> T): T? {
            val started = System.nanoTime()
            return try {
                request().also {
                    trace.record("$stage at ${address.hostAddress}: OK in ${(System.nanoTime() - started) / 1_000_000} ms")
                }
            } catch (error: Exception) {
                if (!stage.startsWith("DLNA") && error is SocketTimeoutException) timedOut = true
                trace.record("$stage at ${address.hostAddress}: ${error.diagnosticType()} after " +
                    "${(System.nanoTime() - started) / 1_000_000} ms")
                null
            }
        }
        val controller = SonosController(link)
        val described = locations.mapNotNull { (address, path) ->
            readDescription("Sonos description", address) { controller.describe(address, path) }
        }.associateBy(Room::id).toMutableMap()
        val descriptions = described.size
        val groups = mutableListOf<SonosGroup>()
        val covered = mutableSetOf<String>()
        for (room in described.values.toList()) {
            if (room.id in covered) continue
            val topology = readDescription("Sonos groups", room.address) { controller.topology(room) } ?: continue
            trace.record("Sonos topology from ${room.address.hostAddress}: ${topology.groups.size} groups, " +
                "${topology.members.size} reachable room addresses")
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
                val detail = readDescription("Sonos group member description", member.room.address) {
                    controller.describe(member.room.address, member.descriptionPath)
                }
                if (detail != null && detail.id != id) {
                    trace.record("Sonos group member at ${member.room.address.hostAddress}: description identity differed")
                    continue
                }
                val room = detail ?: member.room
                if (room.name.isNotBlank()) described[id] = room.copy(stereoPair = member.room.stereoPair)
            }
        }
        val dlna = DlnaControl(link)
        val endpoints = renderers.mapNotNull { (address, endpoint) ->
            readDescription("DLNA description", address) { dlna.describe(address, endpoint) }
        }
        val rooms = described.values.filter { it.id in covered }
        val issue = when {
            rooms.isNotEmpty() || locations.isEmpty() -> null
            timedOut -> SonosDiscoveryIssue.TimedOut
            descriptions == 0 -> SonosDiscoveryIssue.DetailsUnavailable
            else -> SonosDiscoveryIssue.GroupsUnavailable
        }
        val summary = "SSDP discovery (DLNA=$includeDlna): $responses replies, ${locations.size} Sonos candidates, " +
            "$descriptions Sonos descriptions, ${groups.size} Sonos groups, ${rooms.size} Sonos rooms, " +
            "${endpoints.size} DLNA receivers" + (issue?.let { " ($it)" } ?: "")
        trace.record(summary)
        Log.d("Outio", summary)
        return Discovery(rooms, Topology(groups), endpoints, issue)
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
