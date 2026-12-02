package at.gibagym.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToLong

data class BackendState(
    val activeSession: WorkoutSession? = null,
    val live: LiveValues? = null,
    val lastRepetition: Repetition? = null,
    val discardedRepetitions: Long = 0,
    val storageFailed: Boolean = false,
)
sealed interface BackendEvent {
    data class SignalGap(val missingBatches: Long) : BackendEvent
    data class RepetitionSaved(val repetition: Repetition) : BackendEvent
    data class EvaluationUpdated(val repetition: Repetition) : BackendEvent
    data class EvaluationFailed(val repetitionId: String) : BackendEvent
    data object StorageFailed : BackendEvent
}

/** App API. Recording writes are ordered on a bounded queue outside the signal path. */
class GymBackend(
    private val repository: TrainingRepository,
    private val classifier: RepClassifier = NoClassifier,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val retention: RetentionPolicy = RetentionPolicy(),
    private val inferenceTimeoutMs: Long = 1000,
    private val requireMeasuredRest: Boolean = false,
    private val recordingWriteCapacity: Int = 8,
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val predictions = Channel<Repetition>(32)
    private val mutableState = MutableStateFlow(BackendState())
    private val mutableEvents = MutableSharedFlow<BackendEvent>(extraBufferCapacity = 64)
    private val mutableLiveFrames = MutableSharedFlow<LiveValues>(extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val state: StateFlow<BackendState> = mutableState.asStateFlow()
    /** Transient notifications; durable repetition results are always in the repository. */
    val events: SharedFlow<BackendEvent> = mutableEvents.asSharedFlow()
    /** Timestamped points for the live plot. Slow collectors skip outdated display points. */
    val liveFrames: SharedFlow<LiveValues> = mutableLiveFrames.asSharedFlow()
    private var session: WorkoutSession? = null
    private var engine: CoreEngine? = null
    private var gate: BatchGate? = null
    private var writer: WorkoutWrites? = null
    private var calibration: MvcCalibration? = null
    private var calibrationOwner: String? = null
    private val raw = mutableListOf<SensorBatch>()
    private var closed = false
    private var closing = false
    private var initialized = false
    private var lastLiveMicros = Long.MIN_VALUE
    private val worker = scope.launch {
        for (rep in predictions) {
            val prediction = try {
                val result = withTimeout(inferenceTimeoutMs) { classifier.classify(rep.features) }
                require(result.status == EvaluationStatus.CLASSIFIED && result.modelVersion == classifier.modelVersion)
                require(!result.label.isNullOrBlank() && result.label.length <= 128)
                require(result.confidence?.let { it.isFinite() && it in 0.0..1.0 } == true)
                result
            } catch (e: TimeoutCancellationException) {
                Prediction(EvaluationStatus.FAILED, classifier.modelVersion)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { Prediction(EvaluationStatus.FAILED, classifier.modelVersion) }
            try {
                withContext(Dispatchers.IO) {
                    // Only repetitions already committed by the writer reach this worker.
                    repository.updatePrediction(rep.id, prediction)
                    val updated = repository.repetitions(rep.sessionId).firstOrNull { it.id == rep.id }
                        ?: return@withContext // May have been deleted while inference was running.
                    mutableState.update { state ->
                        val latest = state.lastRepetition
                        if (latest?.id == rep.id) state.copy(lastRepetition = latest.copy(prediction = prediction))
                        else state
                    }
                    mutableEvents.tryEmit(BackendEvent.EvaluationUpdated(updated))
                    if (prediction.status == EvaluationStatus.FAILED)
                        mutableEvents.tryEmit(BackendEvent.EvaluationFailed(rep.id))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutableState.update { it.copy(storageFailed = true) }
                mutableEvents.tryEmit(BackendEvent.StorageFailed)
            }
        }
    }

    init {
        require(inferenceTimeoutMs in 1..60000)
        require(recordingWriteCapacity in 1..128)
    }

    private suspend fun <T> access(drainWrites: Boolean = true, block: suspend () -> T): T =
        withContext(if (drainWrites) Dispatchers.IO else Dispatchers.Default) {
        mutex.withLock {
            check(!closed) { "Backend is closed" }
            check(!closing) { "Backend is shutting down" }
            if (!initialized) {
                repository.recoverInterrupted(nowMs())
                repository.applyRetention(nowMs(), retention)
                initialized = true
            }
            if (drainWrites) settleWrites()
            else writer?.failure?.let { throw it }
            block()
        }
    }

    private suspend fun settleWrites() {
        val pending = writer ?: return
        pending.awaitPending()
        if (pending.failure != null) {
            writer = null
            clearRecording()
        }
    }

    private fun clearRecording() {
        session = null
        engine = null
        gate = null
        raw.clear()
        mutableState.update { it.copy(activeSession = null, live = null) }
    }
    suspend fun createProfile(pseudonym: String, consentVersion: String, retainRaw: Boolean = false): Profile = access {
        newProfile(pseudonym, consentVersion, retainRaw).also(repository::createProfile)
    }

    /** Creates a local account with a new training profile. Null means the email is already registered. */
    suspend fun registerLocalAccount(
        email: String, password: CharArray, pseudonym: String, consentVersion: String, retainRaw: Boolean = false,
    ): Profile? {
        val accounts = localAccountStore()
        val normalized = requireNotNull(LocalPasswords.normalizedEmail(email)) { "Invalid email address" }
        require(LocalPasswords.validLength(password) && password.any { !it.isWhitespace() }) {
            "Password must contain 15 to 128 characters and at least one non-whitespace character"
        }
        val profile = newProfile(pseudonym, consentVersion, retainRaw)
        val credential = withContext(Dispatchers.Default) { LocalPasswords.create(profile.id, password) }
        return access { if (accounts.createLocalAccount(normalized, profile, credential)) profile else null }
    }

    /** Returns the training profile if the local credentials are valid. */
    suspend fun loginLocalAccount(email: String, password: CharArray): Profile? {
        val accounts = localAccountStore()
        val normalized = LocalPasswords.normalizedEmail(email) ?: return null
        if (!LocalPasswords.validLength(password)) return null
        val credential = access { accounts.localAccount(normalized) }
        val verified = withContext(Dispatchers.Default) { LocalPasswords.matches(password, credential) }
        if (!verified || credential == null) return null
        return access { repository.profile(credential.profileId) }
    }

    private fun localAccountStore(): LocalAccountStore =
        checkNotNull(repository as? LocalAccountStore) { "Local accounts are unavailable in this backend" }

    private fun newProfile(pseudonym: String, consentVersion: String, retainRaw: Boolean): Profile {
        require(pseudonym.isNotBlank() && pseudonym.length <= 80)
        require(consentVersion.isNotBlank() && consentVersion.length <= 40)
        val now = nowMs()
        return Profile(pseudonym = pseudonym.trim(), createdAtMs = now,
            consent = Consent(consentVersion, now, true, retainRaw))
    }
    suspend fun profiles(): List<Profile> = access { repository.profiles() }

    suspend fun beginCalibration(profileId: String, config: SignalConfig) = access {
        check(session == null && calibration == null) { "Finish current recording or calibration" }
        require(repository.profile(profileId)?.consent?.trainingData == true) { "Training consent required" }
        calibration = MvcCalibration(config, requireMeasuredRest = requireMeasuredRest)
        calibrationOwner = profileId
    }
    suspend fun calibrateRest(batch: SensorBatch) = access {
        checkNotNull(calibration) { "No calibration started" }.acceptRest(batch)
    }
    suspend fun finishRestCalibration(): Map<String, Double> = access {
        checkNotNull(calibration) { "No calibration started" }.finishRest()
    }
    suspend fun calibrate(batch: SensorBatch) = access {
        checkNotNull(calibration) { "No calibration started" }.accept(batch)
    }
    suspend fun finishCalibrationTrial(channelIds: Set<String>? = null): ReferenceTrial = access {
        val active = checkNotNull(calibration) { "No calibration started" }
        if (channelIds == null) active.finishReferenceTrial() else active.finishReferenceTrial(channelIds)
    }
    suspend fun discardCalibrationTrial() = access {
        checkNotNull(calibration) { "No calibration started" }.discardReferenceTrial()
    }
    suspend fun finishCalibration(): Calibration = access {
        val result = checkNotNull(calibration) { "No calibration started" }.finish(checkNotNull(calibrationOwner), nowMs())
        repository.saveCalibration(result)
        calibration = null
        calibrationOwner = null
        result
    }
    suspend fun cancelCalibration() = access { calibration = null; calibrationOwner = null }
    suspend fun calibrations(profileId: String): List<Calibration> = access { repository.calibrations(profileId) }

    suspend fun startWorkout(profileId: String, exercise: Exercise, calibrationId: String, retainRaw: Boolean = false,
        source: MeasurementSource = MeasurementSource.UNSPECIFIED): WorkoutSession = access {
        check(session == null && calibration == null) { "Another recording is active" }
        val profile = requireNotNull(repository.profile(profileId))
        require(profile.consent.trainingData && (!retainRaw || profile.consent.rawData)) { "Consent required" }
        val mvc = requireNotNull(repository.calibrations(profileId).find { it.id == calibrationId }) { "Calibration not found" }
        require(mvc.expiresAtMs > nowMs()) { "Calibration expired" }
        require(!requireMeasuredRest || mvc.hasMeasuredRest) { "A measured resting reference is required" }
        exercise.validate(mvc.config)
        require(classifier.featureSchemaVersion == 1) { "Unsupported classifier feature schema" }
        val created = WorkoutSession(profileId = profileId, exercise = exercise, calibration = mvc,
            startedAtMs = nowMs(), retainRaw = retainRaw, source = source)
        repository.createSession(created)
        writer = WorkoutWrites(scope, recordingWriteCapacity) { reportRecordingFailure(created.id) }
        session = created
        engine = CoreEngine(mvc, exercise)
        gate = BatchGate(mvc.config)
        raw.clear()
        lastLiveMicros = Long.MIN_VALUE
        mutableState.value = BackendState(activeSession = created)
        created
    }

    /** Backpressure: caller must await this method; do not launch an unbounded coroutine per packet. */
    suspend fun ingest(batch: SensorBatch) = access(drainWrites = false) {
        var current = checkNotNull(session) { "No workout started" }
        val engine = checkNotNull(engine)
        val writes = checkNotNull(writer)
        val lost = checkNotNull(gate).accept(batch)
        try {
            if (lost > 0) {
                val discarded = engine.recording
                engine.gap()
                raw.clear()
                current = current.copy(droppedBatches = current.droppedBatches + lost)
                val snapshot = current
                writes.submit { repository.updateSession(snapshot) }
                session = current
                if (discarded) mutableState.update { it.copy(discardedRepetitions = it.discardedRepetitions + 1) }
                mutableEvents.tryEmit(BackendEvent.SignalGap(lost))
            }
            val rawFrames = mutableListOf<SampleFrame>()
            var rawStart = 0L
            fun flushRaw() {
                if (rawFrames.isNotEmpty()) {
                    raw.add(batch.copy(firstSampleMicros = rawStart, frames = rawFrames.toList()))
                    rawFrames.clear()
                }
            }
            for ((index, frame) in batch.frames.withIndex()) {
                val time = batch.firstSampleMicros + (index * 1_000_000.0 / batch.sampleRateHz).roundToLong()
                val wasRecording = engine.recording
                val output = engine.accept(frame, time)
                if (current.retainRaw && (wasRecording || engine.recording)) {
                    if (rawFrames.isEmpty()) rawStart = time
                    rawFrames.add(frame)
                }
                val live = if (lost > 0) output.live.copy(quality = Quality.SIGNAL_GAP,
                    targetToSynergistRatio = null, targetSharePercent = null) else output.live
                mutableLiveFrames.tryEmit(live)
                if (lastLiveMicros == Long.MIN_VALUE || time - lastLiveMicros >= 20_000 || index == batch.frames.lastIndex) {
                    mutableState.update { if (writes.failure != null) it else it.copy(activeSession = current, live = live) }
                    lastLiveMicros = time
                }
                if (output.discarded) {
                    raw.clear(); rawFrames.clear()
                    mutableState.update { it.copy(discardedRepetitions = it.discardedRepetitions + 1) }
                }
                output.completed?.let { completed ->
                    flushRaw()
                    val evaluate = classifier !== NoClassifier
                    val rep = Repetition(sessionId = current.id, number = current.repetitions + 1,
                        startedMicros = completed.start, endedMicros = completed.end,
                        features = completed.features,
                        prediction = if (evaluate) Prediction(EvaluationStatus.PENDING, classifier.modelVersion)
                            else Prediction(EvaluationStatus.UNAVAILABLE))
                    current = current.copy(repetitions = rep.number)
                    val snapshot = current
                    val rawChunk = if (current.retainRaw) RawChunk(rep.id, raw.toList()) else null
                    writes.submit { persistRepetition(snapshot, rep, rawChunk, evaluate) }
                    session = current
                    raw.clear()
                    mutableState.update { if (writes.failure != null) it else it.copy(activeSession = current) }
                }
            }
            flushRaw()
        } catch (e: Exception) {
            writes.fail(e)
            raw.clear()
            throw e
        }
    }

    private fun persistRepetition(session: WorkoutSession, rep: Repetition, raw: RawChunk?, evaluate: Boolean) {
        repository.saveRepetition(session, rep, raw)
        mutableState.update { it.copy(lastRepetition = rep) }
        mutableEvents.tryEmit(BackendEvent.RepetitionSaved(rep))
        if (evaluate && !predictions.trySend(rep).isSuccess) {
            val failed = Prediction(EvaluationStatus.FAILED, classifier.modelVersion)
            repository.updatePrediction(rep.id, failed)
            mutableState.update { it.copy(lastRepetition = rep.copy(prediction = failed)) }
            mutableEvents.tryEmit(BackendEvent.EvaluationFailed(rep.id))
        }
    }

    private fun reportRecordingFailure(sessionId: String) {
        runCatching {
            repository.session(sessionId)?.let { saved ->
                repository.updateSession(saved.copy(status = SessionStatus.INTERRUPTED,
                    endedAtMs = nowMs().coerceAtLeast(saved.startedAtMs)))
            }
        }
        mutableState.update { it.copy(activeSession = null, live = null, storageFailed = true) }
        mutableEvents.tryEmit(BackendEvent.StorageFailed)
    }
    suspend fun stopWorkout(): WorkoutSession = access { finishWorkout(SessionStatus.COMPLETED) }
    suspend fun interruptWorkout(): WorkoutSession = access { finishWorkout(SessionStatus.INTERRUPTED) }
    private suspend fun finishWorkout(status: SessionStatus): WorkoutSession {
        val ended = checkNotNull(session) { "No workout started" }.let {
            it.copy(endedAtMs = nowMs().coerceAtLeast(it.startedAtMs), status = status)
        }
        writer?.close()
        writer = null
        return try {
            repository.updateSession(ended)
            ended
        } catch (e: Exception) {
            reportRecordingFailure(ended.id)
            throw e
        } finally {
            clearRecording()
        }
    }
    suspend fun sessions(profileId: String): List<WorkoutSession> = access { repository.sessions(profileId) }
    suspend fun repetitions(sessionId: String): List<Repetition> = access { repository.repetitions(sessionId) }
    suspend fun labelRepetition(profileId: String, repetitionId: String, label: String, source: String) = access {
        require(label.isNotBlank() && label.length <= 128 && source.isNotBlank() && source.length <= 128)
        repository.labelRepetition(profileId, repetitionId, ReferenceLabel(label, source, nowMs()))
        mutableState.value.lastRepetition?.takeIf { it.id == repetitionId }?.let {
            mutableState.value = mutableState.value.copy(lastRepetition = it.copy(referenceLabel = ReferenceLabel(label, source, nowMs())))
        }
    }
    suspend fun exportProfile(profileId: String, includeRaw: Boolean = false): ProfileExport = access {
        repository.exportProfile(profileId, nowMs(), includeRaw)
    }
    suspend fun exportSession(profileId: String, sessionId: String, includeRaw: Boolean = false): ProfileExport =
        exportProfile(profileId, includeRaw).forSession(sessionId)
    suspend fun deleteSession(profileId: String, sessionId: String) = access {
        check(session?.id != sessionId) { "Stop workout first" }
        repository.deleteSession(profileId, sessionId)
    }
    suspend fun updateConsent(profileId: String, trainingData: Boolean, rawData: Boolean, version: String) = access {
        require(!rawData || trainingData)
        require(version.isNotBlank() && version.length <= 40)
        if (session?.profileId == profileId) finishWorkout(SessionStatus.INTERRUPTED)
        if (calibrationOwner == profileId) { calibration = null; calibrationOwner = null }
        repository.updateConsent(profileId, Consent(version, nowMs(), trainingData, rawData))
    }
    suspend fun deleteProfile(profileId: String) = access {
        val clearState = session?.profileId == profileId || mutableState.value.lastRepetition?.let {
            repository.session(it.sessionId)?.profileId == profileId
        } == true
        if (session?.profileId == profileId) { writer?.close(); writer = null; clearRecording() }
        if (calibrationOwner == profileId) { calibration = null; calibrationOwner = null }
        repository.deleteProfile(profileId)
        if (clearState) mutableState.value = BackendState()
    }
    suspend fun applyRetention() = access { repository.applyRetention(nowMs(), retention) }
    suspend fun awaitEvaluations() {
        // Observe durable results, including work still queued for the single inference worker.
        while (true) {
            check(!state.value.storageFailed) { "Storage failed while evaluating repetitions" }
            val pending = access { repository.profiles().any { p -> repository.sessions(p.id).any { s ->
                repository.repetitions(s.id).any { it.prediction.status == EvaluationStatus.PENDING }
            } } }
            if (!pending) return
            delay(10)
        }
    }
    suspend fun shutdown(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        val first = mutex.withLock {
            if (closed || closing) false else { closing = true; true }
        }
        if (first) try {
            mutex.withLock {
                settleWrites()
                if (session != null) finishWorkout(SessionStatus.INTERRUPTED)
            }
            predictions.close()
            worker.join()
        } finally {
            worker.cancelAndJoin()
            scope.cancel()
            mutex.withLock { closed = true; repository.close() }
        }
    }
}
