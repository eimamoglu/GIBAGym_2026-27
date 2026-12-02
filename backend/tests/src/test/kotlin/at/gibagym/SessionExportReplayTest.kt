package at.gibagym

import at.gibagym.core.Calibration
import at.gibagym.core.ChannelConfig
import at.gibagym.core.ChannelFeatures
import at.gibagym.core.Consent
import at.gibagym.core.EvaluationStatus
import at.gibagym.core.Exercise
import at.gibagym.core.MeasurementSource
import at.gibagym.core.Prediction
import at.gibagym.core.Profile
import at.gibagym.core.ProfileExport
import at.gibagym.core.RawChunk
import at.gibagym.core.ReferenceLabel
import at.gibagym.core.RepFeatures
import at.gibagym.core.Repetition
import at.gibagym.core.ReplaySource
import at.gibagym.core.SessionStatus
import at.gibagym.core.SignalConfig
import at.gibagym.core.WorkoutSession
import at.gibagym.core.forSession
import at.gibagym.storage.DataExporter
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.StringReader
import java.io.StringWriter

class SessionExportReplayTest {
    private val profile = Profile("profile", "PRIVATE ALIAS", 1L, Consent("v1", 1L, true, true))
    private val configuration = SignalConfig(1000, listOf(ChannelConfig("target", "Biceps"), ChannelConfig("helper", "Triceps")))
    private val calibration = Calibration("historic-mvc", profile.id, 0L, 10L, configuration,
        mapOf("target" to 1.5, "helper" to 1.0), 3500)
    private val exercise = Exercise("curl", "Curl", "target", listOf("helper"))
    private val session = WorkoutSession("replay-session", profile.id, exercise, calibration, 2L, 3L,
        SessionStatus.COMPLETED, source = MeasurementSource.REPLAY)
    private val otherSession = session.copy(id = "second-session", source = MeasurementSource.LIVE)
    private val features = RepFeatures(exerciseId = exercise.id, durationMs = 500L,
        channels = mapOf("target" to ChannelFeatures(60.0, 80.0, 0.9, 0.4, 0, 0, 0.1)),
        targetToSynergistRatio = 2.4)
    private val repetition = Repetition("replay-repetition", session.id, 1, 0L, 500_000L,
        features, Prediction(EvaluationStatus.UNAVAILABLE), ReferenceLabel("=SUM(1,2)", "observer", 2L))
    private val otherRepetition = repetition.copy(id = "second-repetition", sessionId = otherSession.id)
    private val raw = RawChunk(repetition.id, emptyList())
    private val export = ProfileExport(
        exportedAtMs = 5L,
        profile = profile,
        calibrations = listOf(calibration.copy(id = "latest-unrelated-mvc")),
        sessions = listOf(session, otherSession),
        repetitions = listOf(repetition, otherRepetition),
        raw = listOf(raw, RawChunk(otherRepetition.id, emptyList())),
    )

    @Test
    fun `session export isolates selected history and does not disclose the profile`() {
        val scoped = export.forSession(session.id)
        assertEquals(listOf(session), scoped.sessions)
        assertEquals(listOf(calibration), scoped.calibrations)
        assertEquals(listOf(repetition), scoped.repetitions)
        assertEquals(listOf(raw), scoped.raw)
        assertThrows(IllegalArgumentException::class.java) { export.forSession("missing") }

        val json = StringWriter().also { DataExporter.jsonSession(export, session.id, it) }.toString()
        assertTrue(json.contains("REPLAY"))
        assertTrue(json.contains(calibration.id))
        assertTrue(json.contains(repetition.id))
        assertFalse(json.contains(otherSession.id))
        assertFalse(json.contains(otherRepetition.id))
        assertFalse(json.contains(profile.pseudonym))

        val csv = StringWriter().also { DataExporter.csvSession(export, session.id, it) }.toString()
        assertTrue(csv.contains("\"session\",\"REPLAY\"") && csv.contains("\"repetition\",\"REPLAY\""))
        assertTrue(csv.contains("\"'=SUM(1,2)\""))
        assertFalse(csv.contains(otherSession.id))
        assertEquals(3, csv.trimEnd().lines().size)
    }

    @Test
    fun `CSV keeps session provenance for empty sessions and older records`() {
        val olderSession = session.copy(source = null)
        val oldExport = export.copy(sessions = listOf(olderSession), repetitions = emptyList(), raw = emptyList())
        val csv = StringWriter().also { DataExporter.csvSession(oldExport, olderSession.id, it) }.toString()
        assertTrue(csv.contains("\"session\",\"UNSPECIFIED\""))
        assertTrue(csv.contains(olderSession.id))
        assertEquals(2, csv.trimEnd().lines().size)
    }

    @Test
    fun `replay converts frontend CSV to aligned batches and preserves gaps`() = runBlocking {
        val recording = """
            # Demo fixture
            t_ms;ch1_mv;ch0_mv;quality
            0;0.3;0.45;GOOD
            1;0.4;0.5;NOISY
            2;0.0;0.0;NO_CONTACT
            3;0.2;0.4;GOOD
            6;0.6;0.9;GOOD
        """.trimIndent()
        val replay = ReplaySource({ StringReader(recording) }, 1000, mapOf("ch0_mv" to "target", "ch1_mv" to "helper"))
        val batches = replay.batches(realTime = false).toList()

        assertEquals(listOf(0L, 3000L, 6000L), batches.map { it.firstSampleMicros })
        assertEquals(listOf(0L, 1L, 2L), batches.map { it.sequence })
        assertEquals(listOf(2, 1, 1), batches.map { it.frames.size })
        assertEquals(mapOf("target" to 0.45, "helper" to 0.3), batches.first().frames.first().values)
        assertEquals(1, batches.map { it.streamId }.distinct().size)
        assertFalse(batches.first().streamId == replay.batches(realTime = false).toList().first().streamId)
    }

    @Test
    fun `replay rejects reversed timestamps and nonfinite samples`() {
        for (rows in listOf("1;0.45;0.3\n0;0.45;0.3", "0;NaN;0.3")) {
            val replay = ReplaySource({ StringReader("t_ms;ch0_mv;ch1_mv\n$rows") }, 1000,
                mapOf("ch0_mv" to "target", "ch1_mv" to "helper"))
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { replay.batches(realTime = false).toList() }
            }
        }
    }
}
