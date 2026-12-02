package at.gibagym

import at.gibagym.core.ChannelConfig
import at.gibagym.core.Exercise
import at.gibagym.core.GymBackend
import at.gibagym.core.MeasurementSource
import at.gibagym.core.MvcCalibration
import at.gibagym.core.SampleFrame
import at.gibagym.core.SensorBatch
import at.gibagym.core.SignalConfig
import at.gibagym.jvm.openRepository
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.crypto.KeyGenerator

class SignalAlignmentTest {
    private val config = SignalConfig(1_000, listOf(
        ChannelConfig("target", "Zielmuskel"),
        ChannelConfig("target2", "Zweiter Zielmuskel"),
        ChannelConfig("support", "Synergist"),
    ))

    private class Source(private val streamId: String) {
        private var micros = 0L
        private var sequence = 0L

        fun batch(target: Double, target2: Double, support: Double): SensorBatch {
            val frame = SampleFrame(mapOf("target" to target, "target2" to target2, "support" to support))
            val batch = SensorBatch(streamId, sequence++, micros, 1_000, List(50) { frame })
            micros += 50_000
            return batch
        }

        fun skipBatch() {
            sequence++
            micros += 50_000
        }
    }

    @Test fun `calibration requires measured rest and can combine trials for distinct channels`() {
        val mvc = MvcCalibration(config, requireMeasuredRest = true)
        val source = Source("calibration")
        assertThrows(IllegalStateException::class.java) { mvc.accept(source.batch(1.5, 1.0, 0.75)) }

        repeat(19) { mvc.acceptRest(source.batch(0.01, 0.02, 0.2)) }
        mvc.acceptRest(source.batch(1.0, 1.0, 1.0))
        val floors = mvc.finishRest()
        assertEquals(0.01, floors.getValue("target"), 1e-9)
        assertEquals(0.02, floors.getValue("target2"), 1e-9)
        assertEquals(0.2, floors.getValue("support"), 1e-9)

        // Between trials, a deliberate pause is allowed. Each trial still has to be contiguous.
        source.skipBatch()
        repeat(60) { mvc.accept(source.batch(1.5, 0.0, 0.0)) }
        val targetTrial = mvc.finishReferenceTrial(setOf("target"))
        assertEquals(3_000L, targetTrial.durationMs)
        assertEquals(setOf("target"), targetTrial.referenceMv.keys)
        assertThrows(IllegalArgumentException::class.java) { mvc.finish("profile", 100L) }

        mvc.accept(source.batch(0.0, 1.0, 0.75))
        source.skipBatch()
        assertThrows(IllegalArgumentException::class.java) { mvc.accept(source.batch(0.0, 1.0, 0.75)) }
        repeat(60) { mvc.accept(source.batch(0.0, 1.0, 0.75)) }
        mvc.finishReferenceTrial(setOf("target2", "support"))

        val result = mvc.finish("profile", 100L)
        assertTrue(result.hasMeasuredRest)
        assertEquals(2, result.referenceTrials!!.size)
        assertEquals(6_000L, result.durationMs)
        assertEquals(1.5, result.mvc.getValue("target"), 1e-9)
        assertEquals(1.0, result.mvc.getValue("target2"), 1e-9)
        assertEquals(0.75, result.mvc.getValue("support"), 1e-9)
    }

    @Test fun `measured RMS noise gates ratio and both target channels contribute`(@TempDir tempDir: Path) = runBlocking {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val database = tempDir.resolve("training.db")
        val backend = GymBackend(openRepository(database, key), requireMeasuredRest = true)
        val profileId: String
        try {
            profileId = backend.createProfile("Test athlete", "v1").id
            val source = Source("calibration")
            backend.beginCalibration(profileId, config)
            repeat(20) { backend.calibrateRest(source.batch(0.01, 0.02, 0.2)) }
            backend.finishRestCalibration()
            repeat(60) { backend.calibrate(source.batch(1.5, 1.0, 0.75)) }
            val calibration = backend.finishCalibration()

            val exercise = Exercise("compound", "Compound lift", "target", listOf("support"),
                additionalTargetChannels = listOf("target2"))
            val workout = backend.startWorkout(profileId, exercise, calibration.id, source = MeasurementSource.LIVE)
            val live = Source("workout")
            repeat(4) { backend.ingest(live.batch(0.9, 0.3, 0.12)) }
            assertNull(backend.state.value.live!!.targetToSynergistRatio)

            repeat(4) { backend.ingest(live.batch(0.9, 0.3, 0.375)) }
            assertEquals(0.9, backend.state.value.live!!.targetToSynergistRatio!!, 1e-9)
            backend.stopWorkout()
            assertEquals(MeasurementSource.LIVE, backend.sessions(profileId).single { it.id == workout.id }.source)
        } finally {
            backend.shutdown()
        }
        openRepository(database, key).use { repository ->
            val saved = repository.calibrations(profileId).single()
            assertEquals(0.2, saved.noiseFloorMv("support"), 1e-9)
            assertTrue(saved.hasMeasuredRest)
            assertEquals(1, saved.referenceTrials!!.size)
            assertEquals(listOf("target", "target2"), repository.sessions(profileId).single().exercise.targetChannels)
        }
    }
}
