package com.hoozter.outio

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
internal fun OutioScreen(state: OutioState, outio: Outio, onCast: () -> Unit, onWifi: () -> Unit,
                         onTest: (String, String, StreamProfile) -> Unit) {
    var about by rememberSaveable { mutableStateOf(false) }
    var sound by rememberSaveable { mutableStateOf(false) }
    var delayTest by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val sessionRooms = state.phase in setOf(CastPhase.Live, CastPhase.Changing, CastPhase.Stopping) &&
        state.active.isNotEmpty()
    val destinationIds = if (sessionRooms) state.active else state.selectable.toSet()
    if (delayTest) {
        val initialRoom = if (state.phase == CastPhase.Testing) state.benchmark?.receiver else destinationIds.singleOrNull()
        DelayTestScreen(state, outio, initialRoom, onTest, onCast, onWifi) { delayTest = false }
        return
    }
    val confirmed = state.topology.groups.firstOrNull { it.members == destinationIds }
    val rooms = state.rooms.filter { it.id in destinationIds }
        .sortedBy { it.id != confirmed?.coordinator }
    val destination = RoomDestination(rooms, confirmed)
    val available = roomDestinations(state.rooms, state.topology).filterNot {
        it.ids == destination.ids || it.rooms.size == 1 && it.rooms.single().id in destinationIds
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, contentWindowInsets = WindowInsets.safeDrawing) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = listState,
                modifier = Modifier.widthIn(max = 570.dp).fillMaxWidth(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutioMenu(state.mutePhone, outio::mutePhone, { delayTest = true }, { about = true })
                        Box(Modifier.weight(1f)) {
                            OutioWordmark(108.dp)
                        }
                        Rescan(state.scanning) { outio.scan() }
                    }
                }
                item(key = "cast-destination") {
                    CastDestinationCard(destination, state, outio, onCast, onWifi) { sound = true }
                }
                items(available, key = { "room-${it.rooms.first().id}" }) { entry ->
                    if (entry.rooms.size > 1) {
                        ExistingGroupCard(entry, destinationIds, state, outio)
                    } else {
                        OutioCard {
                            val room = entry.rooms.single()
                            RoomRow(room, state, outio, room.id in destinationIds)
                        }
                    }
                }
            }
        }
    }
    if (about) AboutDialog { about = false }
    if (sound && destination.rooms.isNotEmpty()) CastAudioDialog(state, outio, destination) { sound = false }
}

@Composable
private fun OutioMenu(mutePhone: Boolean, onMute: (Boolean) -> Unit, onDelay: () -> Unit,
                      onAbout: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_menu), contentDescription = "Menu")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Delay test") }, onClick = { open = false; onDelay() })
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Settings", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DropdownMenuItem(
                text = { Text("Mute phone while casting") },
                onClick = { onMute(!mutePhone) },
                trailingIcon = { Switch(checked = mutePhone, onCheckedChange = null) },
                modifier = Modifier.semantics {
                    stateDescription = if (mutePhone) "On" else "Off"
                }
            )
            DropdownMenuItem(text = { Text("About") }, onClick = { open = false; onAbout() })
        }
    }
}

@Composable
private fun AboutDialog(onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { OutioWordmark(184.dp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Cast audio from your phone over Wi-Fi to Sonos, AirPlay, DLNA, and Google Cast devices.")
                Text("Developed by hoozter\nVersion ${BuildConfig.VERSION_NAME}")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            TextButton(onClick = { uriHandler.openUri("https://hoozter.com/outio-privacy") }) {
                Text("Privacy policy")
            }
        }
    )
}

@Composable
private fun OutioWordmark(width: Dp) {
    val wordmark = painterResource(R.drawable.outio_wordmark)
    Image(
        wordmark,
        contentDescription = "Outio",
        modifier = Modifier.width(width).aspectRatio(wordmark.intrinsicSize.width / wordmark.intrinsicSize.height)
    )
}

@Composable
private fun CastDestinationCard(destination: RoomDestination, state: OutioState, outio: Outio,
                                onCast: () -> Unit, onWifi: () -> Unit, onSound: () -> Unit) {
    val hasTarget = destination.rooms.isNotEmpty()
    val live = state.phase == CastPhase.Live || state.phase == CastPhase.Changing
    val enabled = state.phase != CastPhase.Stopping && (state.phase != CastPhase.Idle || state.online && hasTarget)
    val status = when {
        state.phase == CastPhase.Starting -> "Starting cast…"
        state.phase == CastPhase.Testing -> state.benchmarkProgress?.let { "Testing $it" } ?: "Preparing delay test…"
        state.phase == CastPhase.Stopping -> "Stopping…"
        state.phase == CastPhase.Changing -> "Updating group…"
        live -> listOf(state.profile.protocol.label, state.liveFormat).filter(String::isNotBlank).joinToString(" · ")
        !state.online -> "Connect to Wi-Fi"
        state.scanning && !hasTarget -> "Scanning for speakers…"
        !hasTarget && state.rooms.isEmpty() -> "No speakers found"
        !hasTarget -> "Select a speaker to cast"
        destination.rooms.size > 1 && destination.group == null -> "Groups on cast"
        else -> null
    }

    OutioCard {
        if (destination.rooms.size > 1) {
            GroupControls(destination, destination.ids, state, outio,
                enabled = state.online && state.phase in setOf(CastPhase.Idle, CastPhase.Live),
                onSelection = { outio.selectRooms(destination.ids, it) }) {
                CastActions(state, hasTarget, status, enabled, onCast, onWifi, onSound)
            }
        } else {
            destination.rooms.singleOrNull()?.let { RoomRow(it, state, outio, selected = true) }
            CastActions(state, hasTarget, status, enabled, onCast, onWifi, onSound)
        }
    }
}

@Composable
private fun CastActions(state: OutioState, hasTarget: Boolean, status: String?, enabled: Boolean,
                        onCast: () -> Unit, onWifi: () -> Unit, onSound: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (hasTarget) {
                TextButton(onClick = onSound, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Icon(painterResource(R.drawable.ic_sound), null, Modifier.size(18.dp))
                    Text("Sound", Modifier.padding(start = 7.dp))
                }
            } else if (status != null) {
                Text(status, style = MaterialTheme.typography.titleMedium)
            }
        }
        Button(onClick = onCast, enabled = enabled) {
            if (state.phase == CastPhase.Idle) {
                Icon(painterResource(R.drawable.ic_outio), null, Modifier.size(20.dp).padding(end = 4.dp))
            }
            Text(if (state.phase == CastPhase.Idle) "Cast" else "Stop")
        }
    }
    if (hasTarget && status != null) Text(status, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!state.online) TextButton(onClick = onWifi) { Text("Wi-Fi settings") }
    state.message?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ExistingGroupCard(destination: RoomDestination, selected: Set<String>, state: OutioState, outio: Outio) {
    val group = requireNotNull(destination.group)
    OutioCard {
        GroupControls(destination, selected, state, outio,
            enabled = state.online && destination.ids == group.members &&
                (state.phase == CastPhase.Idle || state.phase == CastPhase.Live && state.profile.protocol == CastProtocol.Sonos),
            onSelection = { outio.selectGroup(group, it) })
    }
}

@Composable
private fun GroupControls(destination: RoomDestination, selected: Set<String>, state: OutioState,
                          outio: Outio, enabled: Boolean, onSelection: (Boolean) -> Unit,
                          actions: @Composable () -> Unit = {}) {
    var expanded by rememberSaveable(destination.ids.toList()) { mutableStateOf(false) }
    val selectedCount = destination.ids.count { it in selected }
    val chevronColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse speakers" else "Expand speakers") {
                expanded = !expanded
            }.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(destination.title, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (selectedCount in 1 until destination.ids.size) {
                    Text("$selectedCount of ${destination.ids.size} selected",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Canvas(Modifier.size(18.dp).rotate(if (expanded) 180f else 0f)) {
                val left = Offset(size.width * .25f, size.height * .4f)
                val center = Offset(size.width * .5f, size.height * .65f)
                val right = Offset(size.width * .75f, size.height * .4f)
                drawLine(chevronColor, left, center, 2.dp.toPx(), StrokeCap.Round)
                drawLine(chevronColor, center, right, 2.dp.toPx(), StrokeCap.Round)
            }
        }
        SelectionSwitch(destination.title, selectedCount == destination.ids.size, enabled, onSelection)
    }
    GroupAudioControls(destination, state, outio)
    actions()
    if (expanded) {
        destination.rooms.forEach { room ->
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            RoomRow(room, state, outio, room.id in selected)
        }
    }
}

@Composable
private fun GroupAudioControls(destination: RoomDestination, state: OutioState, outio: Outio) {
    val roomAudio = destinationAudio(destination.ids, state.audio)
    val ready = state.online && state.phase in setOf(CastPhase.Idle, CastPhase.Live) &&
        (destination.group == null && state.phase == CastPhase.Idle || destination.group?.members == destination.ids)
    AudioControls(destination.ids, "${destination.title} group", roomAudio.takeIf { ready },
        onEdit = { outio.editGroupVolume(destination.ids) },
        onVolume = { outio.setGroupVolume(destination.ids, destination.group, it) },
        onMute = { outio.muteGroup(destination.ids, destination.group, it) })
}

@Composable
private fun Rescan(scanning: Boolean, onClick: () -> Unit) {
    val angle = if (scanning) {
        val value by rememberInfiniteTransition(label = "scan").animateFloat(
            initialValue = 0f, targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing)), label = "rotation"
        )
        value
    } else 0f
    val color = MaterialTheme.colorScheme.primary
    FilledTonalIconButton(onClick = onClick, enabled = !scanning,
        modifier = Modifier.semantics { contentDescription = "Rescan speakers" }) {
        Canvas(Modifier.size(24.dp).rotate(angle)) {
            val stroke = 2.dp.toPx()
            val inset = size.width * .19f
            val side = size.width - 2 * inset
            drawArc(color, 34f, 294f, false, Offset(inset, inset), Size(side, side),
                style = Stroke(stroke, cap = StrokeCap.Round))
            val point = Offset(size.width * .79f, size.height * .332f)
            drawLine(color, Offset(point.x, point.y - size.width * .19f), point, stroke, StrokeCap.Round)
            drawLine(color, Offset(point.x - size.width * .17f, point.y), point, stroke, StrokeCap.Round)
        }
    }
}

@Composable
private fun RoomRow(room: Room, state: OutioState, outio: Outio, selected: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(room.name, style = MaterialTheme.typography.titleMedium)
            RoomDetails(room)
        }
        val method = state.profile.protocol.takeIf { selected && it in room.routes } ?: room.routes.keys.first()
        ConnectionPicker(room, method, state.phase == CastPhase.Idle, outio)
        val available = state.online && (state.phase == CastPhase.Idle || state.phase == CastPhase.Live &&
            (selected || state.profile.protocol == CastProtocol.Sonos && CastProtocol.Sonos in room.routes))
        SelectionSwitch(room.name, selected, available) { outio.selectRoom(room.id, it) }
    }
    RoomAudioControls(room, state, outio)
}

@Composable
private fun RoomDetails(room: Room) {
    val device = if (room.model.isBlank()) room.address.hostAddress.orEmpty()
        else "${room.model} · ${room.address.hostAddress}"
    Text(device, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SelectionSwitch(name: String, selected: Boolean, enabled: Boolean, onSelection: (Boolean) -> Unit) {
    Switch(checked = selected, enabled = enabled, onCheckedChange = onSelection,
        modifier = Modifier.semantics { contentDescription = "Cast to $name" })
}

@Composable
private fun RoomAudioControls(room: Room, state: OutioState, outio: Outio) {
    AudioControls(room.id, room.name, state.audio[room.id].takeIf {
        state.online && state.phase in setOf(CastPhase.Idle, CastPhase.Live)
    }, onEdit = { outio.editVolume(room.id) }, onVolume = { outio.volume(room.id, it) },
        onMute = { outio.muteRoom(room.id, it) })
}

@Composable
private fun AudioControls(key: Any, label: String, audio: RoomAudio?, onEdit: () -> Unit,
                          onVolume: (Int) -> Unit, onMute: (Boolean) -> Unit) {
    var draft by remember(key) { mutableFloatStateOf(0f) }
    var dragging by remember(key) { mutableStateOf(false) }
    val volume = if (dragging) draft else (audio?.volume ?: 0).toFloat()
    LaunchedEffect(draft, dragging, audio != null) {
        if (dragging && audio != null) {
            delay(100)
            onVolume(draft.roundToInt())
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Slider(value = volume, valueRange = 0f..100f, enabled = audio != null, onValueChange = {
            onEdit()
            draft = it
            dragging = true
        }, onValueChangeFinished = {
            if (dragging && audio != null) onVolume(draft.roundToInt())
            dragging = false
        }, modifier = Modifier.weight(1f).semantics { contentDescription = "$label volume" })
        Text(if (audio == null) "—" else volume.roundToInt().toString(),
            style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 8.dp))
        val action = if (audio?.muted == true) "Unmute" else "Mute"
        TextButton(enabled = audio != null, onClick = { onMute(audio?.muted == false) },
            modifier = Modifier.semantics { contentDescription = "$action $label" }) { Text(action) }
    }
}

@Composable
private fun ConnectionPicker(room: Room, protocol: CastProtocol, enabled: Boolean, outio: Outio) {
    if (room.routes.size == 1) {
        if (protocol != CastProtocol.Sonos) {
            Text(protocol.label, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp))
        }
        return
    }
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(enabled = enabled, onClick = { open = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text("${protocol.label} ▾", style = MaterialTheme.typography.labelLarge)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            room.routes.keys.forEach { available ->
                DropdownMenuItem(text = { Text(available.label) }, onClick = {
                    open = false
                    outio.chooseProtocol(room.id, available)
                })
            }
        }
    }
}
