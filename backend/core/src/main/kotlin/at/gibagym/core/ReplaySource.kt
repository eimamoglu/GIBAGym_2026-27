package at.gibagym.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.Reader
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Converts the frontend recording format (semicolon-separated t_ms, chN_mv, optional quality)
 * into the same batches as the live input. Column mapping and sample rate come from
 * the recording configuration rather than the connected wearable.
 */
class ReplaySource(
    private val openRecording: () -> Reader,
    private val sampleRateHz: Int,
    private val channelColumns: Map<String, String>,
    private val batchSize: Int = 20,
) {
    init {
        require(sampleRateHz in 20..10000)
        require(batchSize in 1..512)
        require(channelColumns.size in 2..16 && channelColumns.values.all(::identifier))
        require(channelColumns.values.toSet().size == channelColumns.size)
        require(channelColumns.keys.all { it.matches(Regex("ch[0-9]+_mv")) })
    }

    /** Collect once per run. Setting [realTime] to false is useful for reproducible tests. */
    fun batches(realTime: Boolean = true): Flow<SensorBatch> = flow {
        val streamId = newId()
        var sequence = 0L
        var firstTimestamp: Long? = null
        var startNanos = 0L
        var batchStart = 0L
        var lastTimestamp = -1L
        val frames = ArrayList<SampleFrame>(batchSize)

        suspend fun emitBatch() {
            if (frames.isEmpty()) return
            if (realTime) {
                val dueNanos = (lastTimestamp - checkNotNull(firstTimestamp)) * 1000L
                val remainingNanos = dueNanos - (System.nanoTime() - startNanos)
                if (remainingNanos > 0L) delay((remainingNanos + 999_999L) / 1_000_000L)
            }
            emit(SensorBatch(streamId, sequence, batchStart, sampleRateHz, frames.toList()))
            sequence = (sequence + 1) and 0xffff_ffffL
            frames.clear()
        }

        openRecording().buffered().use { input ->
            var header: List<String>? = null
            var columnIndices = emptyMap<String, Int>()
            var timestampIndex = -1
            var qualityIndex = -1
            var lineNumber = 0
            while (true) {
                val line = input.readLine()?.trim()?.removePrefix("\uFEFF") ?: break
                lineNumber++
                if (line.isEmpty() || line.startsWith('#')) continue
                val fields = line.split(';').map(String::trim)
                if (header == null) {
                    require(fields.toSet().size == fields.size) { "Duplicate recording column" }
                    timestampIndex = fields.indexOf("t_ms")
                    qualityIndex = fields.indexOf("quality")
                    columnIndices = channelColumns.map { (column, id) -> id to fields.indexOf(column) }.toMap()
                    require(timestampIndex >= 0 && columnIndices.values.all { it >= 0 }) {
                        "Recording is missing t_ms or a configured channel"
                    }
                    header = fields
                    continue
                }
                require(fields.size == header.size) { "Unexpected recording columns at line $lineNumber" }
                val timestamp = timestampMicros(fields[timestampIndex], lineNumber)
                require(timestamp > lastTimestamp) { "Recording times must increase (line $lineNumber)" }
                if (firstTimestamp == null) {
                    firstTimestamp = timestamp
                    startNanos = System.nanoTime()
                }
                val quality = fields.getOrNull(qualityIndex)
                require(quality == null || quality in setOf("GOOD", "NOISY", "NO_CONTACT", "UNKNOWN")) {
                    "Unknown recording signal quality at line $lineNumber"
                }
                if (frames.isNotEmpty() &&
                    (quality == "NO_CONTACT" || abs(timestamp - expectedTimestamp(batchStart, frames.size)) > 1L)) {
                    emitBatch()
                }
                lastTimestamp = timestamp
                // NO_CONTACT represents a missing measurement. Retain NOISY samples so the
                // engine can apply its own criteria to them, including calibration and clipping.
                if (quality == "NO_CONTACT") continue
                val samples = columnIndices.mapValues { (_, index) ->
                    requireNotNull(fields[index].toDoubleOrNull()?.takeIf(Double::isFinite)) {
                        "Invalid recorded amplitude at line $lineNumber"
                    }
                }
                if (frames.isEmpty()) batchStart = timestamp
                frames.add(SampleFrame(samples))
                if (frames.size == batchSize) emitBatch()
            }
            emitBatch()
            require(sequence != 0L) { "Recording contains no usable EMG samples" }
        }
    }.buffer(0).flowOn(Dispatchers.IO)

    private fun expectedTimestamp(start: Long, offset: Int): Long =
        start + (offset * 1_000_000.0 / sampleRateHz).roundToLong()

    private fun timestampMicros(input: String, line: Int): Long {
        val timestamp = try {
            input.toBigDecimalOrNull()?.movePointRight(3)?.longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
        require(timestamp != null && timestamp in 0L..1_000_000_000_000_000L) {
            "Invalid recording timestamp in milliseconds at line $line"
        }
        return timestamp
    }
}
