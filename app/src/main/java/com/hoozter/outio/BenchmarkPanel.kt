package com.hoozter.outio

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

private const val ALL_METHODS = "allMethods"

@Composable
internal fun DelayTestScreen(
    state: OutioState, outio: Outio, initialRoom: String?, onTest: (String, String, StreamProfile) -> Unit,
    onStop: () -> Unit, onWifi: () -> Unit, onBack: () -> Unit
) {
    var selectedId by rememberSaveable { mutableStateOf(initialRoom) }
    val room = state.rooms.firstOrNull { it.id == selectedId }
    val target = room?.let { state.benchmarkTarget(it.id) }
    val profiles = target?.profiles.orEmpty()
    var method by rememberSaveable(selectedId) { mutableStateOf<String?>(null) }
    val testAll = method == ALL_METHODS && profiles.size > 1
    val profile = profiles.firstOrNull { it.name == method } ?: target?.profile(state.profile)
    val idle = state.phase == CastPhase.Idle
    val testing = state.phase == CastPhase.Testing
    val saved = remember(selectedId, outio) { selectedId?.let(outio.preferences::benchmarkFor) }
    val report = (state.benchmark?.takeIf { it.receiver == selectedId } ?: saved)
        ?.takeIf { it.members == setOf(selectedId) }
    val ready = idle && state.online && target != null

    BackHandler(onBack = onBack)
    Scaffold(containerColor = MaterialTheme.colorScheme.background, contentWindowInsets = WindowInsets.safeDrawing) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 570.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), "Back") }
                    Text("Delay test", style = MaterialTheme.typography.headlineSmall)
                }
                OutioCard(verticalPadding = 12.dp) {
                    Text("Speaker", style = MaterialTheme.typography.titleSmall)
                    SpeakerPicker(state.rooms, room, enabled = !testing && state.phase != CastPhase.Stopping) { selectedId = it }
                    if (ready) {
                        Text("Place the phone near ${room.name} with the microphone uncovered.",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                OutioCard(verticalPadding = 12.dp) {
                    when {
                        testing -> {
                            Text(state.benchmarkProgress?.let { "Measuring $it…" } ?: "Preparing test…",
                                style = MaterialTheme.typography.bodyMedium)
                            if (state.benchmarkProgress != null && report?.compare == true && !report.complete) {
                                Text("Method ${report.results.size + 1} of ${report.profiles.size}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
                            TextButton(onClick = onStop) { Text("Stop test") }
                        }
                        state.phase == CastPhase.Live || state.phase == CastPhase.Changing ||
                            state.phase == CastPhase.Starting -> {
                            Text("Stop casting before measuring delay.", style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = onStop) { Text("Stop casting") }
                        }
                        !idle -> Text("Stopping…", style = MaterialTheme.typography.bodyMedium)
                        !state.online -> {
                            Text("Connect to Wi-Fi to find your speakers.")
                            TextButton(onClick = onWifi) { Text("Wi-Fi settings") }
                        }
                        room == null -> {
                            Text(if (state.rooms.isEmpty()) "No speakers found." else "Choose one speaker to measure.",
                                style = MaterialTheme.typography.bodyMedium)
                            if (state.rooms.isEmpty()) TextButton(onClick = { outio.scan() }, enabled = !state.scanning) {
                                Text(if (state.scanning) "Scanning…" else "Refresh speakers")
                            }
                        }
                        target == null -> {
                            Text("Separate ${room.name} from its group in Sonos, then refresh speakers.",
                                style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { outio.scan() }, enabled = !state.scanning) {
                                Text(if (state.scanning) "Scanning…" else "Refresh speakers")
                            }
                        }
                        profile != null -> {
                            Text("Connection methods", style = MaterialTheme.typography.titleSmall)
                            if (profiles.size > 1) {
                                Column(Modifier.selectableGroup().padding(top = 4.dp)) {
                                    MethodOption("All connection methods", testAll) { method = ALL_METHODS }
                                    profiles.forEach { option ->
                                        MethodOption(option.label, !testAll && option == profile) { method = option.name }
                                    }
                                }
                            } else {
                                Text(profile.label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
                            }
                            Button(onClick = { onTest(room.id, if (testAll) "compare" else "current", profile) },
                                modifier = Modifier.padding(top = 8.dp)) {
                                Text("Start test")
                            }
                            if (report != null && !report.complete) {
                                TextButton(onClick = { onTest(room.id, "resume", profile) }) { Text("Resume test") }
                            }
                        }
                    }
                    state.message?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (!testing && report != null && report.results.isNotEmpty()) {
                    BenchmarkResults(report, ready, profiles, target?.profile(state.profile),
                        onUseProfile = { chosen ->
                            outio.chooseProtocol(report.receiver, chosen.protocol, chosen)
                            onBack()
                        })
                }
            }
        }
    }
}

@Composable
private fun SpeakerPicker(rooms: List<Room>, selected: Room?, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth(),
            enabled = enabled && rooms.isNotEmpty()) {
            Text(selected?.name ?: "Choose a speaker", Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            rooms.forEach { room ->
                DropdownMenuItem(text = { Text(room.name) }, onClick = {
                    expanded = false
                    onSelect(room.id)
                })
            }
        }
    }
}

@Composable
private fun MethodOption(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun BenchmarkResults(report: BenchmarkReport, ready: Boolean, profiles: List<StreamProfile>,
                             current: StreamProfile?, onUseProfile: (StreamProfile) -> Unit) {
    var details by rememberSaveable(report.receiver) { mutableStateOf(false) }
    val scale = maxOf(300, report.results.maxOf { it.delays.maxOrNull() ?: 0 } + 30)
    OutioCard(verticalPadding = 14.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (report.compare) "Connection comparison" else "Measured delay",
                style = MaterialTheme.typography.titleMedium)
            report.results.forEachIndexed { index, result ->
                if (index > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                ResultLine(result, scale, details)
            }
            Text("Tone-to-speaker delay. Video apps can have a different offset.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            val recommended = report.recommendation
            if (recommended != null && recommended.profile in profiles) {
                val baseline = report.results.firstOrNull { it.profile == current && it.reliable }?.medianMs
                val fastest = recommended.medianMs
                if (baseline != null && fastest != null && baseline > fastest) {
                    Text("About ${baseline - fastest} ms faster than the current method.", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { onUseProfile(recommended.profile) }, enabled = ready) {
                    Text("Use ${recommended.profile.label} for casting")
                }
            } else if (report.complete && report.compare && report.results.count { it.reliable } > 1) {
                Text("No clear speed advantage within the measured variation.", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Test details") }
        }
    }
}

@Composable
private fun ResultLine(result: BenchmarkResult, scale: Int, details: Boolean) {
    Text(result.profile.label, style = MaterialTheme.typography.labelLarge)
    val median = result.medianMs
    if (median != null) {
        val lowest = result.delays.min()
        val highest = result.delays.max()
        val band = when {
            median < 60 -> "Small delay"
            median < 125 -> "May be noticeable"
            median < 185 -> "Likely noticeable"
            median > 6_000 -> "☕ Coffee tier"
            median >= 1_000 -> "Severe delay"
            else -> "Noticeable delay"
        }
        val delay = if (median < 1_000) "$median ms" else remember(median) {
            val seconds = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
            "${seconds.format(median / 1_000.0)} s"
        }
        Text("About $delay", style = MaterialTheme.typography.headlineMedium)
        Text(band, style = MaterialTheme.typography.bodyMedium)
        val track = MaterialTheme.colorScheme.outlineVariant
        val accent = MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(16.dp).semantics {
            contentDescription = "Measured delay ranges from $lowest to $highest milliseconds"
        }) {
            val y = size.height / 2
            drawLine(track, Offset(1f, y), Offset(size.width - 1f, y), 4.dp.toPx(), StrokeCap.Round)
            for (limit in listOf(60, 125, 185)) {
                val x = size.width * limit / scale
                drawLine(accent.copy(alpha = .55f), Offset(x, y - 4.dp.toPx()), Offset(x, y + 4.dp.toPx()))
            }
            drawLine(accent, Offset(size.width * lowest / scale, y), Offset(size.width * highest / scale, y),
                4.dp.toPx(), StrokeCap.Round)
            drawCircle(accent, 4.dp.toPx(), Offset(size.width * median / scale, y))
        }
        if (details) Text("$lowest–$highest ms · ${result.delays.size}/${PulseProbe.offsets.size} tones detected",
            style = MaterialTheme.typography.bodySmall)
    }
    if (details) {
        result.startupMs?.let { Text("Receiver ready after ${it} ms", style = MaterialTheme.typography.bodySmall) }
        if (result.profile == StreamProfile.AirPlayFast) {
            Text("Uses a smaller sender buffer. Dropouts can increase on weak Wi-Fi.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (result.interruptions > 0) Text("${result.interruptions} sender interruptions",
            style = MaterialTheme.typography.bodySmall)
    }
    result.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}
