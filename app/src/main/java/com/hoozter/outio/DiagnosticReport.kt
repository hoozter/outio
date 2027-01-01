package com.hoozter.outio

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

internal class DiagnosticTrace(private val limit: Int, private val changed: () -> Unit = {}) {
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun record(event: String) {
        add("${Instant.now()} ${diagnosticLine(event)}")
        changed()
    }

    @Synchronized
    fun restore(previous: List<String>) {
        val current = lines.toList()
        lines.clear()
        previous.takeLast(limit).forEach(::add)
        current.forEach(::add)
    }

    @Synchronized
    fun snapshot() = lines.toList()

    private fun add(line: String) {
        if (lines.size == limit) lines.removeFirst()
        lines.addLast(line)
    }
}

internal class DiagnosticReport(context: Context, scope: CoroutineScope) {
    private val scanFile = AtomicFile(File(context.noBackupFilesDir, "discovery-report.txt"))
    private val castFile = AtomicFile(File(context.noBackupFilesDir, "casting-report.txt"))
    private val pending = Channel<Unit>(Channel.CONFLATED)
    private val loaded = CompletableDeferred<Unit>()
    private val scan = AtomicReference<List<String>?>()
    private val casts = DiagnosticTrace(200, ::scheduleWrite)

    init {
        scope.launch {
            var savedScan = read(scanFile)
            var savedCasts = read(castFile)
            scan.compareAndSet(null, savedScan)
            casts.restore(savedCasts)
            loaded.complete(Unit)
            for (event in pending) {
                // Batch bursts of connection events without writing on the audio thread.
                delay(250)
                val latestScan = scan.get()
                val latestCasts = casts.snapshot()
                if (latestScan != null && latestScan != savedScan && write(scanFile, latestScan)) {
                    savedScan = latestScan
                }
                if (latestCasts != savedCasts && write(castFile, latestCasts)) savedCasts = latestCasts
            }
        }
    }

    fun saveScan(trace: DiagnosticTrace) {
        scan.set(trace.snapshot())
        scheduleWrite()
    }

    fun cast(event: String) = casts.record(event)

    suspend fun preview(): String? {
        loaded.await()
        val latestScan = scan.get().orEmpty()
        val latestCasts = casts.snapshot()
        if (latestScan.isEmpty() && latestCasts.isEmpty()) return null
        return buildString {
            appendLine("outio ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine(diagnosticLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
            appendLine()
            appendLine("Latest speaker scan")
            appendLine(latestScan.ifEmpty { listOf("No scan recorded.") }.joinToString("\n"))
            appendLine()
            appendLine("Recent casting events")
            append(latestCasts.ifEmpty { listOf("No cast recorded.") }.joinToString("\n"))
        }
    }

    private fun scheduleWrite() { pending.trySend(Unit) }

    private fun read(file: AtomicFile): List<String> = try {
        file.readFully().decodeToString().lineSequence().filter(String::isNotBlank).toList()
    } catch (_: FileNotFoundException) {
        emptyList()
    } catch (error: IOException) {
        Log.w("Outio", "Could not read diagnostics", error)
        emptyList()
    }

    private fun write(file: AtomicFile, lines: List<String>): Boolean {
        val output = try {
            file.startWrite()
        } catch (error: IOException) {
            Log.w("Outio", "Could not open diagnostics", error)
            return false
        }
        return try {
            output.write(lines.joinToString("\n").encodeToByteArray())
            file.finishWrite(output)
            true
        } catch (error: IOException) {
            file.failWrite(output)
            Log.w("Outio", "Could not save diagnostics", error)
            false
        }
    }
}

private fun diagnosticLine(text: String) = text.take(280).map {
    if (it.isISOControl()) ' ' else it
}.joinToString("")

internal fun Throwable.diagnosticType(): String = when (this) {
    is ReceiverHttpException -> "HTTP ${status}" + (code?.let { ", receiver code $it" } ?: "")
    else -> javaClass.simpleName
}
