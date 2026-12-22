package com.hoozter.outio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun BenchmarkPanel(state: OutioState, onTest: (String) -> Unit,
                            useProfile: (String, CastProtocol, StreamProfile) -> Unit) {
    val selected = state.selectable
    val target = state.benchmarkTarget()
    val ready = state.phase == CastPhase.Idle && state.online && target != null
    val canTest = ready && target?.profiles?.contains(state.profile) == true
    val canCompare = ready && (target?.profiles?.size ?: 0) > 1
    val report = state.benchmark
    val resume = report != null && !report.complete && report.rooms.toSet() == selected.toSet() &&
        report.members == target?.members
    OutioCard(verticalPadding = 15.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("Cast delay", style = MaterialTheme.typography.titleMedium)
            Text(target?.let { "Place the phone near ${it.room.name} with the microphone uncovered." }
                ?: "Select one speaker or an existing Sonos group.",
                style = MaterialTheme.typography.bodySmall)
            if (ready && !canCompare) {
                Text("This speaker has one testable method.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow {
                TextButton(enabled = canTest, onClick = { onTest("current") }) { Text("Test current") }
                TextButton(enabled = canCompare, onClick = { onTest("compare") }) { Text("Compare methods") }
            }
            if (resume) {
                TextButton(enabled = ready, onClick = { onTest("resume") }) { Text("Resume test") }
            }
            if (report != null && report.results.isNotEmpty()) {
                Text(report.roomLabel, style = MaterialTheme.typography.titleSmall)
                val scale = maxOf(300, report.results.maxOf { it.delays.maxOrNull() ?: 0 } + 30)
                for (result in report.results) ResultLine(result, scale)
                Text("Tone-to-speaker delay. Video apps can have a different offset.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                val recommended = report.recommendation
                if (recommended != null && ready && target?.room?.id == report.receiver &&
                    target.members == report.members) {
                    val baseline = report.results.firstOrNull { it.profile == state.profile && it.reliable }?.medianMs
                    val fastest = recommended.medianMs
                    if (baseline != null && fastest != null && baseline > fastest) {
                        Text("About ${baseline - fastest} ms faster than the current method.", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { useProfile(report.receiver, recommended.profile.protocol, recommended.profile) }) {
                        Text("Use ${recommended.profile.label}")
                    }
                } else if (report.complete && report.compare && report.results.count { it.reliable } > 1) {
                    Text("No clear speed advantage within the measured variation.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ResultLine(result: BenchmarkResult, scale: Int) {
    val median = result.medianMs
    Text(result.profile.label, style = MaterialTheme.typography.labelLarge)
    if (median != null) {
        val lowest = result.delays.min()
        val highest = result.delays.max()
        val band = when {
            median < 60 -> "Small delay"
            median < 125 -> "May be noticeable"
            median < 185 -> "Likely noticeable"
            else -> "Likely distracting for video"
        }
        Text("About $median ms · $band", style = MaterialTheme.typography.bodyMedium)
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
        Text("$lowest–$highest ms · ${result.delays.size}/${PulseProbe.offsets.size} tones detected",
            style = MaterialTheme.typography.bodySmall)
    }
    result.startupMs?.let { Text("Receiver ready after ${it} ms", style = MaterialTheme.typography.bodySmall) }
    if (result.profile == StreamProfile.AirPlayFast) {
        Text("Uses a smaller sender buffer. Dropouts can increase on weak Wi-Fi.",
            style = MaterialTheme.typography.bodySmall)
    }
    if (result.interruptions > 0) Text("${result.interruptions} sender interruptions",
        style = MaterialTheme.typography.bodySmall)
    result.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}
