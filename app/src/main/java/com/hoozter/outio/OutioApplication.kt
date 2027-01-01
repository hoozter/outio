package com.hoozter.outio

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

internal enum class CastPhase { Idle, Starting, Live, Changing, Testing, Stopping }
internal data class RoomAudio(val volume: Int, val muted: Boolean)
internal data class OutioState(
    val online: Boolean = false,
    val scanning: Boolean = false,
    val scanned: Boolean = false,
    val rooms: List<Room> = emptyList(),
    val topology: Topology = Topology(emptyList()),
    val selection: List<String> = emptyList(),
    val active: Set<String> = emptySet(),
    val audio: Map<String, RoomAudio> = emptyMap(),
    val mutePhone: Boolean = true,
    val restoreSonos: Boolean = true,
    val tones: ToneProfiles = ToneProfiles(),
    val balances: Map<String, Int> = emptyMap(),
    val phase: CastPhase = CastPhase.Idle,
    val message: String? = null,
    val discoveryNotice: String? = null,
    val sonosRestoreNotice: SonosRestoreNotice? = null,
    val profile: StreamProfile = StreamProfile.Sonos,
    val liveFormat: String = "",
    val benchmark: BenchmarkReport? = null,
    val benchmarkProgress: String? = null
) {
    val selectable = selection.filter { id -> rooms.any { it.id == id } }
}

class OutioApplication : Application() {
    internal lateinit var outio: Outio
        private set

    override fun onCreate() {
        super.onCreate()
        outio = Outio(this)
    }
}

internal class Outio(app: Application) {
    val connectivity = app.getSystemService(ConnectivityManager::class.java)
    val preferences = PreferencesManager(app)
    val phoneAudio = PhoneAudio(app, preferences)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val diagnostics = DiagnosticReport(app, scope)
    val sonosRestore = SonosRestoreRuntime(diagnostics::cast)
    val castLock = Mutex()
    private val volumeLock = Mutex()
    private val discovery = SonosDiscovery(app)
    private val airPlay = AirPlayDiscovery(app)
    val googleCast = GoogleCast(app)
    private val _state = MutableStateFlow(OutioState(
        selection = preferences.selection.orEmpty(), mutePhone = preferences.mutePhone,
        restoreSonos = preferences.restoreSonos,
        profile = preferences.profile, tones = preferences.tones, balances = preferences.balances
    ))
    val state = _state.asStateFlow()
    private val screenVisible = MutableStateFlow(false)
    @Volatile var service: AudioCastService? = null
    private val volumeCommands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val editingVolumeUntil = ConcurrentHashMap<String, Long>()

    init {
        scope.launch { attempt("Restore phone audio", phoneAudio::restore) }
        scope.launch { for (command in volumeCommands) command() }
        connectivity.registerNetworkCallback(WifiLink.request, object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = networkChanged()
            override fun onLost(network: Network) = networkChanged()
        })
        scope.launch {
            val connection = state.map { it.online to it.phase }.distinctUntilChanged()
            combine(screenVisible, connection) { visible, (online, phase) ->
                online && (visible || phase == CastPhase.Live ||
                    (phase == CastPhase.Idle && preferences.pending != null))
            }.distinctUntilChanged().collectLatest { polling ->
                if (!polling) return@collectLatest
                while (true) {
                    delay(if (state.value.phase == CastPhase.Live) 2_500 else 6_000)
                    val current = state.value
                    if (!current.online || current.scanning) continue
                    if (current.phase == CastPhase.Idle && preferences.pending != null) {
                        scan(quiet = true)
                    } else if (screenVisible.value && current.phase == CastPhase.Idle) {
                        refreshIdleTopology()
                    }
                    if (screenVisible.value || current.phase == CastPhase.Live) {
                        refreshAudio(onlyActive = !screenVisible.value)
                    }
                }
            }
        }
    }

    fun onScreenVisibilityChanged(visible: Boolean) {
        screenVisible.value = visible
        val current = state.value
        if (visible && current.phase == CastPhase.Idle && !current.scanned) scan()
    }

    private fun networkChanged() {
        val online = WifiLink.current(connectivity) != null
        update { it.copy(online = online) }
        service?.checkNetwork()
        if (state.value.phase == CastPhase.Idle) {
            if (online && screenVisible.value) scan()
            else update { it.copy(scanned = false) }
        }
    }

    fun scan(quiet: Boolean = false) {
        val link = WifiLink.current(connectivity)
        if (link == null) {
            update { it.copy(online = false, scanning = false, discoveryNotice = null) }
            val trace = DiagnosticTrace(1)
            trace.record("Discovery could not start: no IPv4 Wi-Fi connection. VPN active=${activeVpn()}")
            diagnostics.saveScan(trace)
            return
        }
        val previous = state.value
        if (previous.scanning || !_state.compareAndSet(previous, previous.copy(
                online = true, scanning = true, message = if (quiet) previous.message else null,
                discoveryNotice = if (quiet) previous.discoveryNotice else null
            ))) return
        scope.launch {
            val trace = DiagnosticTrace(260)
            try {
                val properties = connectivity.getLinkProperties(link.network)
                val prefix = properties?.linkAddresses?.firstOrNull { it.address == link.address }?.prefixLength
                trace.record("Scan started on ${properties?.interfaceName ?: "Wi-Fi"}, " +
                    "${link.address.hostAddress}${prefix?.let { "/$it" } ?: ""}, VPN active=${activeVpn()}")
                val (result, rooms) = coroutineScope {
                    val air = async { discoveryAttempt("AirPlay", trace) { airPlay.scan(link) } }
                    val cast = async { discoveryAttempt("Google Cast", trace) { googleCast.scan(link) } }
                    val local = async {
                        try {
                            Result.success(discovery.scan(link, retrySonos = !quiet, trace))
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            trace.record("Sonos/UPnP scan failed: ${error.diagnosticType()}")
                            Result.failure(error)
                        }
                    }
                    val other = air.await() + cast.await()
                    val sonos = local.await().getOrElse { error ->
                        if (other.isEmpty()) throw error
                        Log.w("Outio", "Sonos/UPnP discovery failed", error)
                        Discovery(emptyList(), Topology(emptyList()), emptyList())
                    }
                    sonos to mergeReceivers(sonos.rooms, sonos.dlna + other)
                }
                val current = WifiLink.current(connectivity)
                if (current?.network != link.network || current?.address != link.address) {
                    trace.record("Results discarded because the Wi-Fi link changed during the scan.")
                    return@launch
                }
                rooms.take(40).forEach { room ->
                    trace.record("Listed receiver at ${room.address.hostAddress}: " +
                        room.routes.keys.joinToString { it.label })
                }
                trace.record("Scan completed with ${rooms.size} visible devices.")
                val notice = result.sonosIssue?.message ?: if (rooms.isEmpty() && activeVpn()) {
                    "A VPN is active and may be blocking local discovery."
                } else null
                update {
                    it.copy(rooms = rooms, topology = result.topology, scanned = true, discoveryNotice = notice)
                }
                if (state.value.phase == CastPhase.Idle && rooms.isNotEmpty()) {
                    if (preferences.selection == null) {
                        val first = rooms.firstOrNull { CastProtocol.Sonos in it.routes } ?: rooms.first()
                        chooseProtocol(first.id, first.routes.keys.first())
                    } else {
                        val selected = state.value.selectable
                        val room = rooms.firstOrNull { it.id == selected.firstOrNull() }
                        if (room != null && state.value.profile.protocol !in room.routes) {
                            update { it.copy(profile = StreamProfile.default(room.routes.keys.first())) }
                        }
                    }
                }
                recover(link)
                refreshAudio()
            } catch (error: Exception) {
                trace.record("Scan ended: ${error.diagnosticType()}")
                failure("Scan for speakers", error)
            } finally {
                diagnostics.saveScan(trace)
                update { it.copy(scanning = false) }
            }
        }
    }

    private fun activeVpn() = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    private suspend fun discoveryAttempt(
        name: String, trace: DiagnosticTrace, scan: suspend () -> List<ReceiverEndpoint>
    ): List<ReceiverEndpoint> =
        try {
            scan().also { trace.record("$name discovery found ${it.size} endpoints.") }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            trace.record("$name discovery failed: ${error.diagnosticType()}")
            Log.w("Outio", "$name discovery failed", error)
            emptyList()
        }

    private suspend fun recover(link: WifiLink) {
        if (state.value.phase != CastPhase.Idle || preferences.pending == null) return
        castLock.withLock {
            if (state.value.phase != CastPhase.Idle || preferences.pending == null) return
            val controller = SonosController(link)
            attemptSuspend("Finish Sonos cleanup") {
                applySonosRestore(SonosSession(controller, state.value.rooms.associateBy(Room::id), preferences,
                    sonosRestore).recover())
            }
            if (preferences.pending != null) {
                message("Waiting for a Sonos speaker to reconnect")
            } else if (state.value.message == "Waiting for a Sonos speaker to reconnect") {
                message(null)
            }
        }
    }

    fun selectRoom(id: String, selected: Boolean) {
        val current = state.value
        val room = current.rooms.firstOrNull { it.id == id } ?: return
        if (selected && current.phase == CastPhase.Idle && (
                CastProtocol.Sonos !in room.routes || current.profile.protocol != CastProtocol.Sonos
            )) {
            chooseProtocol(id, current.profile.protocol.takeIf { it in room.routes } ?: room.routes.keys.first())
            return
        }
        selectRooms(listOf(id), selected)
    }

    fun selectGroup(group: SonosGroup, selected: Boolean) {
        val current = state.value
        if (current.topology.groupFor(group.coordinator) != group) return
        val ids = listOf(group.coordinator) + (group.members - group.coordinator)
        if (selected && current.phase == CastPhase.Idle && current.profile.protocol != CastProtocol.Sonos) {
            chooseProtocol(group.coordinator, CastProtocol.Sonos)
        } else {
            selectRooms(ids, selected)
        }
    }

    fun selectRooms(ids: Collection<String>, selected: Boolean) {
        val current = state.value
        if (current.phase == CastPhase.Live) {
            service?.selectRooms(ids, selected)
        } else if (current.phase == CastPhase.Idle) {
            saveSelection(if (selected) (current.selection + ids).distinct() else current.selection - ids.toSet())
        }
    }

    fun chooseProtocol(id: String, protocol: CastProtocol, profile: StreamProfile = StreamProfile.default(protocol)) {
        val current = state.value
        if (current.phase != CastPhase.Idle || current.rooms.none { it.id == id && protocol in it.routes }) return
        val group = if (protocol == CastProtocol.Sonos) current.topology.groupFor(id)?.members.orEmpty() else emptySet()
        saveSelection((listOf(id) + group).distinct())
        preferences.profile = profile
        update { it.copy(profile = profile, message = null) }
    }

    fun saveBenchmark(report: BenchmarkReport) {
        preferences.saveBenchmark(report)
        update { it.copy(benchmark = report) }
    }

    fun saveSelection(ids: List<String>) {
        preferences.selection = ids
        update { it.copy(selection = ids) }
    }

    fun mutePhone(enabled: Boolean) {
        preferences.mutePhone = enabled
        update { it.copy(mutePhone = enabled) }
        service?.applyPhoneMute()
    }

    fun restoreSonos(enabled: Boolean) {
        preferences.restoreSonos = enabled
        update { it.copy(restoreSonos = enabled) }
    }

    fun applySonosRestore(outcome: SonosRestoreOutcome?) {
        if (outcome == null) return
        update { state -> state.copy(topology = state.topology.updatedBy(outcome.groups),
            sonosRestoreNotice = outcome.notice) }
    }

    fun editVolume(id: String) {
        editingVolumeUntil[id] = android.os.SystemClock.elapsedRealtime() + 1500
    }

    fun volume(id: String, value: Int) = changeAudio(id) { active, controller, room ->
        when {
            active != null -> active.volume(value)
            CastProtocol.Sonos in room.routes -> { SonosController(controller).setVolume(room, value) }
            else -> (room.routes[CastProtocol.Dlna] as? ReceiverRoute.Dlna)?.let {
                DlnaControl(controller).volume(it, value)
            }
        }
    }

    fun muteRoom(id: String, enabled: Boolean) = changeAudio(id) { active, controller, room ->
        when {
            active != null -> active.mute(enabled)
            CastProtocol.Sonos in room.routes -> { SonosController(controller).setMuted(room, enabled) }
            else -> (room.routes[CastProtocol.Dlna] as? ReceiverRoute.Dlna)?.let {
                DlnaControl(controller).mute(it, enabled)
            }
        }
    }

    fun editGroupVolume(members: Set<String>) = members.forEach(::editVolume)

    fun setGroupVolume(members: Set<String>, group: SonosGroup?, value: Int) =
        changeSonosGroup(members, group) { controller, rooms ->
            val volumes = rooms.map(controller::volume)
            val targets = shiftGroupVolumes(volumes, value)
            rooms.zip(targets).forEach { (room, target) ->
                attempt("Adjust ${room.name} volume") { controller.setVolume(room, target) }
            }
        }

    fun muteGroup(members: Set<String>, group: SonosGroup?, muted: Boolean) =
        changeSonosGroup(members, group) { controller, rooms ->
            rooms.forEach { room ->
                attempt("Adjust ${room.name} mute") { controller.setMuted(room, muted) }
            }
        }

    fun groupVolume(delta: Int) {
        val current = state.value
        val active = current.active
        if (current.phase != CastPhase.Live || active.isEmpty()) return
        if (current.profile.protocol != CastProtocol.Sonos) {
            val id = active.singleOrNull() ?: return
            changeAudio(id) { receiver, _, _ ->
                val volume = receiver?.audio()?.volume ?: return@changeAudio
                receiver.volume(volume + delta)
            }
            return
        }
        val group = current.topology.groups.firstOrNull { it.members == active } ?: return
        changeSonosGroup(active, group, activeOnly = true) { controller, rooms ->
            rooms.forEach { room ->
                attempt("Adjust ${room.name} volume") {
                    controller.setVolume(room, controller.volume(room) + delta)
                }
            }
        }
    }

    private fun changeSonosGroup(members: Set<String>, group: SonosGroup?, activeOnly: Boolean = false,
                                 action: (SonosController, List<Room>) -> Unit) {
        if (members.isEmpty()) return
        volumeCommands.trySend {
            volumeLock.withLock {
                castLock.withLock groupLock@{
                    val state = state.value
                    val link = WifiLink.current(connectivity) ?: return@groupLock
                    if (state.phase != CastPhase.Idle && state.phase != CastPhase.Live) return@groupLock
                    if (activeOnly && (state.phase != CastPhase.Live || state.active != members)) return@groupLock
                    if (group == null && (state.phase != CastPhase.Idle || state.selectable.toSet() != members)) return@groupLock
                    val rooms = state.rooms.filter { it.id in members && CastProtocol.Sonos in it.routes }
                    if (rooms.size != members.size) return@groupLock
                    val controller = SonosController(link)
                    attempt("Adjust group audio") {
                        if (group != null) {
                            val coordinator = rooms.first { it.id == group.coordinator }
                            check(controller.topology(coordinator).groupFor(coordinator.id) == group) {
                                "The Sonos group changed"
                            }
                        }
                        action(controller, rooms)
                    }
                    rooms.forEach { readAudio(link, it) }
                    service?.syncRemoteVolume()
                }
            }
        }
    }

    private fun changeAudio(id: String, action: suspend (ReceiverPlayback?, WifiLink, Room) -> Unit) {
        volumeCommands.trySend {
            volumeLock.withLock {
                val link = WifiLink.current(connectivity) ?: return@withLock
                val room = state.value.rooms.firstOrNull { it.id == id } ?: return@withLock
                attemptSuspend("Adjust ${room.name}") { action(service?.receiverFor(id), link, room) }
                readAudio(link, room)
                service?.syncRemoteVolume()
            }
        }
    }

    private suspend fun refreshIdleTopology() = castLock.withLock {
        val current = state.value
        if (current.phase != CastPhase.Idle || current.scanning) return@withLock
        val link = WifiLink.current(connectivity) ?: return@withLock
        val sonos = SonosController(link)
        val fresh = current.rooms.firstNotNullOfOrNull { room ->
            if (CastProtocol.Sonos !in room.routes) null
            else runCatching { sonos.topology(room).groups }.getOrNull()?.takeIf(List<SonosGroup>::isNotEmpty)
        } ?: return@withLock
        update { state ->
            if (state.phase == CastPhase.Idle && state.rooms == current.rooms && !state.scanning) {
                state.copy(topology = state.topology.updatedBy(fresh))
            } else state
        }
    }

    private suspend fun refreshAudio(onlyActive: Boolean = false) {
        val link = WifiLink.current(connectivity) ?: return
        val current = state.value
        for (room in current.rooms) {
            if (onlyActive && room.id !in current.active) continue
            // Let volume actions run between receiver reads, including when a speaker is slow.
            volumeLock.withLock {
                if (state.value.phase == CastPhase.Testing) return
                if ((editingVolumeUntil[room.id] ?: 0) <= android.os.SystemClock.elapsedRealtime()) {
                    readAudio(link, room)
                }
            }
        }
        service?.syncRemoteVolume()
    }

    private suspend fun readAudio(link: WifiLink, room: Room) {
        val audio = try {
            val connected = service?.receiverFor(room.id)
            when {
                connected != null -> connected.audio()
                CastProtocol.Sonos in room.routes -> SonosController(link).let {
                    RoomAudio(it.volume(room), it.muted(room))
                }
                else -> (room.routes[CastProtocol.Dlna] as? ReceiverRoute.Dlna)?.let {
                    DlnaControl(link).audio(it)
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
        update {
            if (it.audio[room.id] == audio) it
            else it.copy(audio = if (audio == null) it.audio - room.id else it.audio + (room.id to audio))
        }
    }

    fun update(transform: (OutioState) -> OutioState) = _state.update(transform)

    fun setTone(id: String?, edit: (ToneSettings) -> ToneSettings) = update {
        it.copy(tones = it.tones.edit(id, edit(it.tones.forOutput(id))))
    }

    fun setBalance(id: String, balance: Int) = update {
        it.copy(balances = if (balance == 0) it.balances - id else it.balances + (id to balance))
    }

    fun saveTone() { preferences.tones = state.value.tones }

    fun saveBalances() { preferences.balances = state.value.balances }
    fun message(text: String?) = update { it.copy(message = text) }

    fun failure(action: String, error: Exception) {
        if (error is CancellationException) throw error
        Log.w("Outio", action, error)
        message("$action · ${error.message ?: "Please try again"}")
    }

    fun attempt(action: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            failure(action, error)
        }
    }

    suspend fun attemptSuspend(action: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            failure(action, error)
        }
    }
}
