package com.hoozter.outio

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.hoozter.outio.airplay.AirPlayFeatures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address

internal class AirPlayDiscovery(context: Context) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)

    suspend fun scan(link: WifiLink): List<ReceiverEndpoint> {
        val records = mutableListOf<ReceiverEndpoint>()
        val lock = wifi.createMulticastLock("Outio AirPlay discovery")
        lock.acquire()
        try {
            withTimeoutOrNull(3_200) {
                callbackFlow {
                    val listeners = listOf("_airplay._tcp", "_raop._tcp").mapNotNull { type ->
                        val listener = object : NsdManager.DiscoveryListener {
                            override fun onDiscoveryStarted(type: String) = Unit
                            override fun onDiscoveryStopped(type: String) = Unit
                            override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
                            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
                            override fun onServiceLost(service: NsdServiceInfo) = Unit
                            override fun onServiceFound(service: NsdServiceInfo) { trySend(service to type) }
                        }
                        runCatching { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
                            .getOrNull()?.let { listener }
                    }
                    awaitClose { listeners.forEach { runCatching { manager.stopServiceDiscovery(it) } } }
                }.collect { (advertised, type) ->
                    resolve(advertised, link, type == "_raop._tcp")?.let(records::add)
                }
            }
        } finally {
            lock.release()
        }
        return records.groupBy(ReceiverEndpoint::address).values.mapNotNull { endpoints ->
            val primary = endpoints.firstOrNull { (it.route as ReceiverRoute.AirPlay).features.classicPort == null }
                ?: return@mapNotNull endpoints.firstOrNull()
            val classic = endpoints.firstNotNullOfOrNull { (it.route as ReceiverRoute.AirPlay).features.classicPort }
                ?: return@mapNotNull primary
            val route = primary.route as ReceiverRoute.AirPlay
            primary.copy(route = route.copy(features = route.features.copy(classicPort = classic)))
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo, link: WifiLink, classic: Boolean): ReceiverEndpoint? {
        val result = CompletableDeferred<NsdServiceInfo?>()
        manager.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(service: NsdServiceInfo, error: Int) { result.complete(null) }
            override fun onServiceResolved(service: NsdServiceInfo) { result.complete(service) }
        })
        val resolved = withTimeoutOrNull(750) { result.await() } ?: return null
        val address = if (Build.VERSION.SDK_INT >= 34) {
            resolved.hostAddresses.filterIsInstance<Inet4Address>().firstOrNull(link::permits)
        } else {
            (resolved.host as? Inet4Address)?.takeIf(link::permits)
        } ?: return null
        fun txt(name: String) = resolved.attributes[name]?.toString(Charsets.UTF_8)
        val port = resolved.port.takeIf { it in 1..65535 } ?: return null
        val flags = AirPlayFeatures.parseBits(txt("flags") ?: txt("sf"))
        val features = AirPlayFeatures(AirPlayFeatures.parseBits(txt("features") ?: txt("ft")),
            txt("pw")?.lowercase() in setOf("true", "1") || flags and 0x80L != 0L,
            port.takeIf { classic })
        val name = if (classic) resolved.serviceName.substringAfter('@') else resolved.serviceName
        val id = txt("deviceid") ?: if (classic) resolved.serviceName.substringBefore('@')
            else "$name@${address.hostAddress}"
        return ReceiverEndpoint(address, "airplay:$id", name, (txt("model") ?: txt("am")).orEmpty(),
            CastProtocol.AirPlay, ReceiverRoute.AirPlay(port, features))
    }
}
