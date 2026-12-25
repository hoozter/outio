package com.hoozter.outio

import org.w3c.dom.Element
import java.net.Inet4Address
import java.net.URI

internal class DlnaControl(link: WifiLink) {
    private val http = LocalHttp(link)

    fun describe(address: Inet4Address, descriptor: URI): ReceiverEndpoint? {
        val root = xml(http.request(descriptor))
        val device = root.elements("device").firstOrNull {
            it.value("deviceType").startsWith("urn:schemas-upnp-org:device:MediaRenderer:")
        } ?: return null
        val id = device.value("UDN").takeIf { it.isNotBlank() } ?: return null
        val name = device.value("friendlyName").ifBlank { device.value("modelName") }
        val urlBase = root.value("URLBase").let {
            if (it.isBlank()) descriptor else descriptor.resolve(it)
        }
        fun service(name: String): ReceiverRoute.Dlna.Service? = device.elements("service").firstNotNullOfOrNull {
            val type = it.value("serviceType")
            if (!type.startsWith("urn:schemas-upnp-org:service:$name:")) return@firstNotNullOfOrNull null
            val endpoint = urlBase.resolve(it.value("controlURL"))
            if (!endpoint.isLocalDescription(address)) null else ReceiverRoute.Dlna.Service(type, endpoint)
        }
        val transport = service("AVTransport") ?: return null
        return ReceiverEndpoint(address, "dlna:$id", name, device.value("modelName"), CastProtocol.Dlna,
            ReceiverRoute.Dlna(transport, service("RenderingControl"), service("ConnectionManager")))
    }

    fun stream(route: ReceiverRoute.Dlna, uri: String, contentType: String, title: String) {
        val metadata = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>${escape(title)}</dc:title><upnp:class>object.item.audioItem.audioBroadcast</upnp:class><res protocolInfo="http-get:*:$contentType:*">${escape(uri)}</res></item></DIDL-Lite>"""
        setUri(route, uri, metadata)
    }

    fun contentType(route: ReceiverRoute.Dlna): String {
        val connection = route.connection ?: return "audio/wav"
        val sinks = runCatching { http.soap(connection.url, connection.type, "GetProtocolInfo").value("Sink") }
            .getOrDefault("")
        return sinks.split(',').mapNotNull { it.trim().split(':').getOrNull(2) }.firstOrNull {
            it.lowercase() in setOf("audio/wav", "audio/x-wav", "audio/wave")
        } ?: "audio/wav"
    }

    fun setUri(route: ReceiverRoute.Dlna, uri: String, metadata: String) =
        transport(route, "SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to metadata)

    fun play(route: ReceiverRoute.Dlna) = transport(route, "Play", "Speed" to "1")
    fun stop(route: ReceiverRoute.Dlna) = transport(route, "Stop")
    fun state(route: ReceiverRoute.Dlna) = transport(route, "GetTransportInfo").value("CurrentTransportState")
    fun media(route: ReceiverRoute.Dlna) = transport(route, "GetMediaInfo")

    fun audio(route: ReceiverRoute.Dlna) = route.rendering?.let {
        RoomAudio(rendering(it, "GetVolume").value("CurrentVolume").toInt(),
            rendering(it, "GetMute").value("CurrentMute") in setOf("1", "true"))
    }

    fun volume(route: ReceiverRoute.Dlna, value: Int) = rendering(requireNotNull(route.rendering),
        "SetVolume", "DesiredVolume" to value.coerceIn(0, 100).toString())

    fun mute(route: ReceiverRoute.Dlna, value: Boolean) = rendering(requireNotNull(route.rendering),
        "SetMute", "DesiredMute" to if (value) "1" else "0")

    private fun rendering(service: ReceiverRoute.Dlna.Service, action: String, vararg args: Pair<String, String>) =
        call(service, action, "Channel" to "Master", *args)

    private fun transport(route: ReceiverRoute.Dlna, action: String, vararg args: Pair<String, String>) =
        call(route.transport, action, *args)

    private fun call(service: ReceiverRoute.Dlna.Service, action: String, vararg args: Pair<String, String>): Element =
        http.soap(service.url, service.type, action, "InstanceID" to "0", *args)
}

internal fun URI.isLocalDescription(address: Inet4Address) = scheme == "http" && host == address.hostAddress &&
    (port == -1 || port in 1..65535) && userInfo == null && fragment == null && rawPath?.startsWith("/") == true
