package at.gibagym.storage

import at.gibagym.core.MeasurementSource
import at.gibagym.core.ProfileExport
import at.gibagym.core.Repetition
import at.gibagym.core.forSession
import com.google.gson.GsonBuilder
import java.io.Writer

/** Caller chooses the destination (Android SAF). Exports intentionally contain plaintext. */
object DataExporter {
    private val json = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()
    private val repetitionColumns = listOf("schema_version", "session_id", "exercise_id", "rep_number",
        "duration_ms", "channel_id", "mean_mvc_percent", "peak_mvc_percent", "mean_rms_mv",
        "mean_absolute_mv", "zero_crossings", "slope_sign_changes", "waveform_length_mv",
        "target_synergist_ratio", "evaluation_status", "label", "confidence", "model_version",
        "reference_label", "reference_source", "reference_labeled_at_ms")

    fun json(data: ProfileExport, writer: Writer) {
        json.toJson(data, writer)
        writer.flush()
    }

    /** Session JSON omits the profile's pseudonym, consent, and unrelated history. */
    fun jsonSession(data: ProfileExport, sessionId: String, writer: Writer) {
        val scoped = data.forSession(sessionId)
        val session = scoped.sessions.single()
        json.toJson(mapOf(
            "schemaVersion" to scoped.schemaVersion,
            "exportedAtMs" to scoped.exportedAtMs,
            "source" to (session.source ?: MeasurementSource.UNSPECIFIED),
            "session" to session,
            "repetitions" to scoped.repetitions,
            "raw" to scoped.raw,
        ), writer)
        writer.flush()
    }

    fun csv(data: ProfileExport, writer: Writer) {
        writer.csvRow(repetitionColumns)
        for (repetition in data.repetitions.sortedWith(compareBy({ it.sessionId }, { it.number }))) {
            for (channel in repetition.features.channels.keys) writer.csvRow(repetition.values(channel))
        }
        writer.flush()
    }

    /** One session row followed by a row for each channel of each repetition. */
    fun csvSession(data: ProfileExport, sessionId: String, writer: Writer) {
        val scoped = data.forSession(sessionId)
        val session = scoped.sessions.single()
        val sessionColumns = listOf("record_type", "measurement_source", "session_started_at_ms",
            "session_ended_at_ms", "session_status", "calibration_id")
        val sessionMetadata = listOf(session.source ?: MeasurementSource.UNSPECIFIED,
            session.startedAtMs, session.endedAtMs, session.status, session.calibration.id)
        writer.csvRow(sessionColumns + repetitionColumns)
        writer.csvRow(listOf("session") + sessionMetadata +
            listOf(scoped.schemaVersion, session.id, session.exercise.id) +
            List(repetitionColumns.size - 3) { null })
        for (repetition in scoped.repetitions.sortedBy { it.number }) {
            for (channel in repetition.features.channels.keys) {
                writer.csvRow(listOf("repetition") + sessionMetadata + repetition.values(channel))
            }
        }
        writer.flush()
    }

    private fun Repetition.values(channel: String): List<Any?> {
        val feature = features.channels.getValue(channel)
        return listOf(features.schemaVersion, sessionId, features.exerciseId, number, features.durationMs,
            channel, feature.meanPercentMvc, feature.peakPercentMvc, feature.meanRmsMv,
            feature.meanAbsoluteMv, feature.zeroCrossings, feature.slopeSignChanges, feature.waveformLengthMv,
            features.targetToSynergistRatio, prediction.status, prediction.label, prediction.confidence,
            prediction.modelVersion, referenceLabel?.label, referenceLabel?.source, referenceLabel?.labeledAtMs)
    }

    private fun Writer.csvRow(values: List<Any?>) {
        write(values.joinToString(",") { value ->
            var text = value?.toString().orEmpty()
            if (value is String && (text.firstOrNull() in listOf('\t', '\r', '\n') ||
                        text.trimStart().firstOrNull() in listOf('=', '+', '-', '@'))) text = "'" + text
            "\"" + text.replace("\"", "\"\"") + "\""
        } + "\r\n")
    }
}
