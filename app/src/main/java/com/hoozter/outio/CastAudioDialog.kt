package com.hoozter.outio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun CastAudioDialog(state: OutioState, outio: Outio, destination: RoomDestination,
                             onDismiss: () -> Unit) {
    val output = destination.rooms.singleOrNull()
    val id = output?.id
    val tone = state.tones.forOutput(id)
    val balance = output?.let { state.balances[it.id] } ?: 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sound") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val title = if (output?.stereoPair == true) "${destination.title} · Stereo pair" else destination.title
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Equalizer", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(tone.enabled, { enabled ->
                        outio.setTone(id) { it.copy(enabled = enabled) }
                        outio.saveTone()
                    }, modifier = Modifier.semantics { contentDescription = "Equalizer" })
                }
                EqBand("Bass", tone.bass, tone.enabled, outio::saveTone) { value ->
                    outio.setTone(id) { it.copy(bass = value) }
                }
                EqBand("Mid", tone.mid, tone.enabled, outio::saveTone) { value ->
                    outio.setTone(id) { it.copy(mid = value) }
                }
                EqBand("Treble", tone.treble, tone.enabled, outio::saveTone) { value ->
                    outio.setTone(id) { it.copy(treble = value) }
                }
                TextButton(onClick = {
                    outio.setTone(id) { ToneSettings(enabled = it.enabled) }
                    outio.saveTone()
                }, enabled = tone.bass != 0 || tone.mid != 0 || tone.treble != 0) { Text("Reset EQ") }
                if (output != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Stereo balance",
                            Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = {
                            outio.setBalance(output.id, 0)
                            outio.saveBalances()
                        }, enabled = balance != 0) { Text("Centre") }
                    }
                    val position = when {
                        balance < 0 -> "${abs(balance)}% left"
                        balance > 0 -> "$balance% right"
                        else -> "Centred"
                    }
                    Slider(balance.toFloat(), { outio.setBalance(output.id, it.roundToInt()) },
                        valueRange = -100f..100f, onValueChangeFinished = outio::saveBalances,
                        modifier = Modifier.semantics {
                            contentDescription = "Stereo balance"
                            stateDescription = position
                        })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Left")
                        Text("Right")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )
}

@Composable
private fun EqBand(label: String, value: Int, enabled: Boolean, onFinished: () -> Unit,
                   onChange: (Int) -> Unit) {
    val level = if (value > 0) "+$value dB" else "$value dB"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(level)
    }
    Slider(value.toFloat(), { onChange(it.roundToInt()) }, enabled = enabled, valueRange = -12f..12f,
        steps = 23, onValueChangeFinished = onFinished, modifier = Modifier.semantics {
            contentDescription = label
            stateDescription = level
        })
}
