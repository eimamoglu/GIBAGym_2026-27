package at.gibagym

import at.gibagym.core.*
import at.gibagym.jvm.*
import at.gibagym.storage.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlin.math.PI
import kotlin.math.sin

class BackendTest {
    @TempDir lateinit var dir: Path
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val config = SignalConfig(1000, listOf(ChannelConfig("target", "Biceps"), ChannelConfig("helper", "Triceps")))
    private val exercise = Exercise("curl", "Curl", "target", listOf("helper"))
    private var clock = 1_800_000_000_000L
    private fun repository(name: String = "training.db") = openRepository(dir.resolve(name), key)
    private fun profile(raw: Boolean = false) = Profile(pseudonym = "PRIVATE-NAME-47", createdAtMs = clock,
        consent = Consent("v1", clock, true, raw))
    private fun calibration(p: Profile, config: SignalConfig = this.config) = Calibration(profileId = p.id,
        createdAtMs = clock, expiresAtMs = clock + 86_400_000L, config = config,
        mvc = mapOf("target" to 1.5, "helper" to 1.0), durationMs = 3500)
    private class Source(private val config: SignalConfig) {
        var seq = 0L
        var micros = 0L
        fun batch(target: Double, helper: Double = 0.0, count: Int = 20): SensorBatch {
            val b = SensorBatch("stream", seq++, micros, config.sampleRateHz,
                List(count) { SampleFrame(mapOf("target" to target, "helper" to helper)) })
            micros += count * 1_000_000L / config.sampleRateHz
            return b
        }
        suspend fun feed(backend: GymBackend, target: Double, helper: Double, ms: Int) {
            repeat(ms / 20) { backend.ingest(batch(target, helper)) }
        }
        suspend fun rep(backend: GymBackend) {
            feed(backend, .9, .25, 800)
            feed(backend, 0.0, 0.0, 500)
        }
    }
    private suspend fun start(raw: Boolean = false, classifier: RepClassifier = NoClassifier,
        timeout: Long = 1000): Triple<GymBackend, Profile, WorkoutSession> {
        val repo = repository()
        val p = profile(raw)
        repo.createProfile(p)
        val c = calibration(p)
        repo.saveCalibration(c)
        val backend = GymBackend(repo, classifier, { clock }, inferenceTimeoutMs = timeout)
        val s = backend.startWorkout(p.id, exercise, c.id, raw)
        return Triple(backend, p, s)
    }

    @Test fun `MVC uses same RMS pipeline and rejects silence and clipping`() {
        val mvc = MvcCalibration(config)
        val source = Source(config)
        repeat(175) { mvc.accept(source.batch(1.5, 1.0)) }
        val result = mvc.finish("profile", clock)
        assertEquals(1.5, result.mvc.getValue("target"), 1e-9)
        assertEquals(1.0, result.mvc.getValue("helper"), 1e-9)
        val silent = MvcCalibration(config)
        val s = Source(config)
        repeat(175) { silent.accept(s.batch(0.0)) }
        assertThrows(IllegalArgumentException::class.java) { silent.finish("p", clock) }
        val clipped = MvcCalibration(config)
        val c = Source(config)
        repeat(175) { clipped.accept(c.batch(10.0, 1.0)) }
        assertThrows(IllegalArgumentException::class.java) { clipped.finish("p", clock) }
    }

    @Test fun `complete workout normalizes ratios persists reps and exports without fabricated AI`() = runBlocking {
        val (backend, p, s) = start()
        try {
            val source = Source(config)
            source.feed(backend, .9, .25, 200)
            val live = backend.state.value.live!!
            assertEquals(60.0, live.channels.getValue("target").percentMvc, 1e-8)
            assertEquals(25.0, live.channels.getValue("helper").percentMvc, 1e-8)
            assertEquals(2.4, live.targetToSynergistRatio!!, 1e-8)
            source.feed(backend, 0.0, 0.0, 500) // short first contraction is discarded
            repeat(3) { source.rep(backend) }
            backend.stopWorkout()
            val reps = backend.repetitions(s.id)
            assertEquals(3, reps.size)
            assertEquals(listOf(1, 2, 3), reps.map { it.number })
            assertTrue(reps.all { it.prediction.status == EvaluationStatus.UNAVAILABLE })
            val export = backend.exportProfile(p.id, true)
            assertTrue(export.raw.isEmpty())
            assertEquals(SessionStatus.COMPLETED, export.sessions.single().status)
            val json = StringWriter().also { DataExporter.json(export, it) }.toString()
            val csv = StringWriter().also { DataExporter.csv(export, it) }.toString()
            assertTrue(json.contains("PRIVATE-NAME-47"))
            assertEquals(7, csv.trim().lines().size)
            assertTrue(csv.startsWith("\"schema_version\""))
        } finally { backend.shutdown() }
        repository().use { repo -> assertEquals(3, repo.repetitions(s.id).size) }
    }

    @Test fun `zero synergist has undefined ratio and percentages above MVC stay unclamped`() = runBlocking {
        val (backend, _, _) = start()
        try {
            Source(config).feed(backend, 1.8, 0.0, 100)
            val live = backend.state.value.live!!
            assertEquals(120.0, live.channels.getValue("target").percentMvc, 1e-8)
            assertNull(live.targetToSynergistRatio)
            assertTrue(live.overload)
        } finally { backend.shutdown() }
    }

    @Test fun `input rejects NaN wrong channels rates replay and reverse timestamps atomically`() = runBlocking {
        val (backend, _, _) = start()
        try {
            val source = Source(config)
            val original = source.batch(.5, .2)
            suspend fun rejected(b: SensorBatch) {
                var rejected = false
                try { backend.ingest(b) } catch (_: IllegalArgumentException) { rejected = true }
                assertTrue(rejected)
            }
            rejected(original.copy(frames = listOf(SampleFrame(mapOf("target" to Double.NaN, "helper" to .2)))))
            rejected(original.copy(sampleRateHz = 2000))
            rejected(original.copy(frames = listOf(SampleFrame(mapOf("target" to .5)))))
            backend.ingest(original)
            rejected(original)
            rejected(source.batch(.5).copy(firstSampleMicros = 0))
        } finally { backend.shutdown() }
    }

    @Test fun `sequence wrap is valid and gaps discard partial repetitions`() = runBlocking {
        val (backend, _, session) = start()
        try {
            val source = Source(config)
            source.seq = 0xffffffffL
            backend.ingest(source.batch(.9))
            source.seq = 0
            backend.ingest(source.batch(.9))
            source.feed(backend, .9, .25, 400)
            source.seq += 2
            backend.ingest(source.batch(0.0))
            source.feed(backend, 0.0, 0.0, 500)
            assertTrue(backend.repetitions(session.id).isEmpty())
            assertEquals(2, backend.state.value.activeSession!!.droppedBatches)
            source.rep(backend)
            assertEquals(1, backend.repetitions(session.id).size)
        } finally { backend.shutdown() }
    }

    @Test fun `encrypted persistence hides payloads and wrong keys fail without resetting database`() {
        val p = profile()
        repository().use { repo -> repo.createProfile(p); repo.saveCalibration(calibration(p)) }
        val bytes = Files.readAllBytes(dir.resolve("training.db"))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(p.pseudonym))
        val wrong = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertThrows(GeneralSecurityException::class.java) { openRepository(dir.resolve("training.db"), wrong) }
        repository().use { assertEquals(p, it.profile(p.id)) }
    }

    @Test fun `AES GCM rejects tampering changed metadata and uses fresh IVs`() {
        val cipher = RecordCipher(key)
        val a = cipher.encrypt("secret".toByteArray(), "aad")
        val b = cipher.encrypt("secret".toByteArray(), "aad")
        assertFalse(a.contentEquals(b))
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(a, "wrong") }
        a[a.lastIndex] = (a.last().toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(a, "aad") }
    }

    @Test fun `raw retention requires explicit consent and withdrawal deletes stored raw`() = runBlocking {
        val (backend, p, s) = start(true)
        try {
            Source(config).rep(backend)
            assertEquals(1, backend.exportProfile(p.id, true).raw.size)
            backend.updateConsent(p.id, true, false, "v2")
            assertTrue(backend.exportProfile(p.id, true).raw.isEmpty())
            assertEquals(SessionStatus.INTERRUPTED, backend.sessions(p.id).single().status)
            assertEquals(1, backend.repetitions(s.id).size)
        } finally { backend.shutdown() }
    }

    @Test fun `profile deletion cascades sessions reps raw and calibrations while other profile survives`() = runBlocking {
        val (backend, p, _) = start(true)
        try {
            val other = backend.createProfile("Other", "v1")
            Source(config).rep(backend)
            backend.deleteProfile(p.id)
            assertEquals(listOf(other), backend.profiles())
            assertTrue(backend.sessions(p.id).isEmpty())
            assertTrue(backend.calibrations(p.id).isEmpty())
        } finally { backend.shutdown() }
        JdbcDatabase(dir.resolve("training.db")).use { db ->
            assertEquals(0L, db.query("SELECT count(*) AS n FROM records").single().long("n"))
            assertTrue(db.query("PRAGMA foreign_key_check").isEmpty())
        }
    }

    @Test fun `retention removes expired sessions and raw but preserves recent sessions`() = runBlocking {
        val (backend, p, _) = start(true)
        try {
            Source(config).rep(backend)
            backend.stopWorkout()
            clock += 8 * 86_400_000L
            backend.applyRetention()
            assertTrue(backend.exportProfile(p.id, true).raw.isEmpty())
            assertEquals(1, backend.sessions(p.id).size)
            clock += 90 * 86_400_000L
            backend.applyRetention()
            assertTrue(backend.sessions(p.id).isEmpty())
            assertTrue(backend.calibrations(p.id).isEmpty())
        } finally { backend.shutdown() }
    }

    @Test fun `crash recovery marks open sessions interrupted`() {
        val p = profile()
        var sessionId = ""
        repository().use { repo ->
            repo.createProfile(p)
            val c = calibration(p); repo.saveCalibration(c)
            val s = WorkoutSession(profileId = p.id, exercise = exercise, calibration = c, startedAtMs = clock)
            repo.createSession(s); sessionId = s.id
        }
        repository().use { repo ->
            repo.recoverInterrupted(clock + 1000)
            assertEquals(SessionStatus.INTERRUPTED, repo.session(sessionId)!!.status)
        }
    }

    @Test fun `classifier runs off ingest path and results are persisted`() = runBlocking {
        val classifier = object : RepClassifier {
            override val featureSchemaVersion = 1
            override val modelVersion = "test-v1"
            override suspend fun classify(features: RepFeatures): Prediction {
                delay(30)
                return Prediction(EvaluationStatus.CLASSIFIED, modelVersion, "reference-test", .85)
            }
        }
        val (backend, _, s) = start(classifier = classifier)
        try {
            Source(config).rep(backend)
            withTimeout(5000) { backend.awaitEvaluations() }
            assertEquals("reference-test", backend.repetitions(s.id).single().prediction.label)
        } finally { backend.shutdown() }
    }

    @Test fun `classifier errors and timeout are failures rather than good repetitions`() = runBlocking {
        val classifier = object : RepClassifier {
            override val featureSchemaVersion = 1
            override val modelVersion = "test-slow"
            override suspend fun classify(features: RepFeatures): Prediction { delay(1000); error("timeout") }
        }
        val (backend, _, s) = start(classifier = classifier, timeout = 10)
        try {
            Source(config).rep(backend)
            withTimeout(5000) { backend.awaitEvaluations() }
            assertEquals(EvaluationStatus.FAILED, backend.repetitions(s.id).single().prediction.status)
        } finally { backend.shutdown() }
    }

    @Test fun `session deletion cannot cross profile boundary`() = runBlocking {
        val (backend, _, s) = start()
        try {
            backend.stopWorkout()
            val other = backend.createProfile("Other", "v1")
            var rejected = false
            try { backend.deleteSession(other.id, s.id) } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        } finally { backend.shutdown() }
    }

    @Test fun `bipolar mode removes DC and normalizes an oscillating signal`() = runBlocking {
        val bipolar = config.copy(mode = SignalMode.BIPOLAR)
        val repo = repository()
        val p = profile(); repo.createProfile(p)
        val backend = GymBackend(repo, nowMs = { clock })
        try {
            var seq = 0L
            var time = 0L
            fun batch(scale: Double): SensorBatch {
                val b = SensorBatch("oscillator", seq++, time, 1000, List(20) { i ->
                    val phase = 2 * PI * 100 * (time / 1000 + i) / 1000.0
                    SampleFrame(mapOf("target" to (2.0 + 1.5 * scale * sin(phase)), "helper" to (2.0 + scale * sin(phase))))
                })
                time += 20000
                return b
            }
            backend.beginCalibration(p.id, bipolar)
            repeat(175) { backend.calibrate(batch(1.0)) }
            val mvc = backend.finishCalibration()
            assertTrue(mvc.mvc.getValue("target") in .9..1.2)
            backend.startWorkout(p.id, exercise, mvc.id)
            seq = 0; time = 0
            repeat(20) { backend.ingest(batch(.5)) }
            assertEquals(50.0, backend.state.value.live!!.channels.getValue("target").percentMvc, 1.0)
        } finally { backend.shutdown() }
    }

    @Test fun `clipped and excessively long contractions cannot become valid partial reps`() = runBlocking {
        val (backend, _, s) = start()
        try {
            val source = Source(config)
            source.feed(backend, .9, .25, 500)
            backend.ingest(source.batch(10.0, .25))
            source.feed(backend, .9, .25, 500)
            source.feed(backend, 0.0, 0.0, 500)
            assertTrue(backend.repetitions(s.id).isEmpty())
            source.feed(backend, .9, .25, 11000)
            source.feed(backend, 0.0, 0.0, 500)
            assertTrue(backend.repetitions(s.id).isEmpty())
            source.rep(backend)
            assertEquals(1, backend.repetitions(s.id).size)
            assertEquals(2, backend.state.value.discardedRepetitions)
        } finally { backend.shutdown() }
    }

    @Test fun `expired calibrations and missing raw consent cannot start a workout`() = runBlocking {
        val repo = repository()
        val p = profile(); repo.createProfile(p)
        val c = calibration(p); repo.saveCalibration(c)
        val backend = GymBackend(repo, nowMs = { clock })
        try {
            var rejected = false
            try { backend.startWorkout(p.id, exercise, c.id, true) } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
            clock = c.expiresAtMs + 1
            rejected = false
            try { backend.startWorkout(p.id, exercise, c.id) } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        } finally { backend.shutdown() }
    }

    @Test fun `reference labels persist separately from predictions and CSV formulas are escaped`() = runBlocking {
        val (backend, p, s) = start()
        try {
            Source(config).rep(backend)
            val rep = backend.repetitions(s.id).single()
            backend.labelRepetition(p.id, rep.id, "=SUM(1,2)", "trainer observation")
            val export = backend.exportProfile(p.id)
            assertEquals(EvaluationStatus.UNAVAILABLE, export.repetitions.single().prediction.status)
            assertEquals("=SUM(1,2)", export.repetitions.single().referenceLabel!!.label)
            val csv = StringWriter().also { DataExporter.csv(export, it) }.toString()
            assertTrue(csv.contains("\"'=SUM(1,2)\""))
        } finally { backend.shutdown() }
    }

    @Test fun `repetition transaction rolls back on invalid raw data`() {
        val p = profile(true)
        repository().use { repo ->
            repo.createProfile(p)
            val c = calibration(p); repo.saveCalibration(c)
            val s = WorkoutSession(profileId = p.id, exercise = exercise, calibration = c, startedAtMs = clock, retainRaw = true)
            repo.createSession(s)
            val rep = Repetition(sessionId = s.id, number = 1, startedMicros = 0, endedMicros = 1000000,
                features = RepFeatures(exerciseId = exercise.id, durationMs = 1000, channels = emptyMap(), targetToSynergistRatio = null),
                prediction = Prediction(EvaluationStatus.UNAVAILABLE))
            assertThrows(IllegalArgumentException::class.java) {
                repo.saveRepetition(s.copy(repetitions = 1), rep, RawChunk("wrong-id", emptyList()))
            }
            assertTrue(repo.repetitions(s.id).isEmpty())
            assertEquals(0, repo.session(s.id)!!.repetitions)
        }
    }

    @Test fun `schema versions newer than this backend are rejected without erasure`() {
        repository().close()
        JdbcDatabase(dir.resolve("training.db")).use { it.execute("PRAGMA user_version = 2") }
        assertThrows(IllegalArgumentException::class.java) { repository() }
        JdbcDatabase(dir.resolve("training.db")).use { assertEquals(2L, it.query("PRAGMA user_version").single().long("user_version")) }
    }

    @Test fun `deleting another profile preserves the active workout state`() = runBlocking {
        val (backend, _, s) = start()
        try {
            val other = backend.createProfile("Other", "v1")
            backend.deleteProfile(other.id)
            assertEquals(s.id, backend.state.value.activeSession!!.id)
            Source(config).rep(backend)
            assertEquals(1, backend.repetitions(s.id).size)
        } finally { backend.shutdown() }
        backend.shutdown()
    }

    @Test fun `a failed write aborts recording and surfaces a storage error`() = runBlocking {
        val real = repository()
        val p = profile(); real.createProfile(p)
        val c = calibration(p); real.saveCalibration(c)
        val broken = object : TrainingRepository by real {
            override fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?) {
                throw java.io.IOException("simulated full disk")
            }
        }
        val backend = GymBackend(broken, nowMs = { clock })
        backend.startWorkout(p.id, exercise, c.id)
        try {
            try { Source(config).rep(backend) } catch (_: java.io.IOException) { /* error detected at next ingest */ }
            val saved = backend.sessions(p.id).single()
            assertTrue(backend.state.value.storageFailed)
            assertNull(backend.state.value.activeSession)
            assertEquals(SessionStatus.INTERRUPTED, saved.status)
            assertTrue(backend.repetitions(saved.id).isEmpty())
        } finally { backend.shutdown() }
    }

    @Test fun `slow recording writes do not stop live values and are drained before workout completion`() = runBlocking {
        val real = repository()
        val p = profile(); real.createProfile(p)
        val c = calibration(p); real.saveCalibration(c)
        val startedWrite = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        val slow = object : TrainingRepository by real {
            override fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?) {
                startedWrite.complete(Unit)
                check(releaseWrite.await(5, TimeUnit.SECONDS))
                real.saveRepetition(session, repetition, raw)
            }
        }
        val backend = GymBackend(slow, nowMs = { clock })
        val s = backend.startWorkout(p.id, exercise, c.id, source = MeasurementSource.REPLAY)
        val source = Source(config)
        try {
            withTimeout(2000) {
                source.rep(backend)
                startedWrite.await()
                source.feed(backend, .15, .10, 100)
            }
            assertEquals(10.0, backend.state.value.live!!.channels.getValue("target").percentMvc, 1e-8)
            assertNull(backend.state.value.lastRepetition)
            releaseWrite.countDown()
            assertEquals(SessionStatus.COMPLETED, backend.stopWorkout().status)
            assertEquals(1, backend.repetitions(s.id).size)
            assertEquals(MeasurementSource.REPLAY, backend.exportSession(p.id, s.id).sessions.single().source)
        } finally {
            releaseWrite.countDown()
            backend.shutdown()
        }
    }

    @Test fun `full storage queue interrupts recording and preserves the already committed repetition`() = runBlocking {
        val real = repository()
        val p = profile(); real.createProfile(p)
        val c = calibration(p); real.saveCalibration(c)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val slow = object : TrainingRepository by real {
            override fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?) {
                started.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                real.saveRepetition(session, repetition, raw)
            }
        }
        val backend = GymBackend(slow, nowMs = { clock }, recordingWriteCapacity = 1)
        val session = backend.startWorkout(p.id, exercise, c.id)
        val source = Source(config)
        try {
            source.rep(backend)
            withTimeout(2000) { started.await() }
            source.rep(backend)
            val failure = runCatching { source.rep(backend) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            release.countDown()
            val durable = backend.sessions(p.id).single()
            assertEquals(SessionStatus.INTERRUPTED, durable.status)
            assertEquals(1, durable.repetitions)
            assertEquals(1, backend.repetitions(session.id).size)
            assertTrue(backend.state.value.storageFailed)
        } finally {
            release.countDown()
            backend.shutdown()
        }
    }
}
