package at.gibagym.android

import at.gibagym.core.Calibration
import at.gibagym.core.Consent
import at.gibagym.core.LocalAccountCredential
import at.gibagym.core.LocalAccountStore
import at.gibagym.core.EvaluationStatus
import at.gibagym.core.Prediction
import at.gibagym.core.Profile
import at.gibagym.core.ProfileExport
import at.gibagym.core.RawChunk
import at.gibagym.core.ReferenceLabel
import at.gibagym.core.Repetition
import at.gibagym.core.RetentionPolicy
import at.gibagym.core.SensorBatch
import at.gibagym.core.SessionStatus
import at.gibagym.core.TrainingRepository
import at.gibagym.core.WorkoutSession
import com.google.gson.Gson
import java.util.concurrent.Callable

/** Domain snapshots stay intact through schema changes. SQLCipher encrypts all Room pages. */
internal class RoomTrainingRepository(
    private val database: TrainingDatabase,
    private val passphrase: ByteArray,
) : TrainingRepository, LocalAccountStore {
    private val dao = database.trainingDao()
    private val json = Gson()

    private fun Calibration.row() = CalibrationRow(id, profileId, createdAtMs, expiresAtMs, json.toJson(this))
    private fun WorkoutSession.row() = SessionRow(id, profileId, startedAtMs, endedAtMs, json.toJson(this))
    private fun Repetition.row() = RepetitionRow(id, sessionId, number, json.toJson(this))
    private fun <T> transaction(block: () -> T): T = database.runInTransaction(Callable(block))
    private fun requireProfile(id: String) = requireNotNull(profile(id)) { "Profile not found" }

    @Synchronized override fun createProfile(profile: Profile) {
        require(profile.consent.trainingData)
        dao.insert(ProfileRow(profile.id, json.toJson(profile)))
    }

    @Synchronized override fun profile(id: String): Profile? =
        dao.profile(id)?.let { json.fromJson(it.payload, Profile::class.java) }

    @Synchronized override fun profiles(): List<Profile> =
        dao.profiles().map { json.fromJson(it.payload, Profile::class.java) }

    @Synchronized override fun createLocalAccount(
        email: String, profile: Profile, credential: LocalAccountCredential,
    ): Boolean = transaction {
        if (dao.localAccount(email) != null) return@transaction false
        require(credential.profileId == profile.id)
        createProfile(profile)
        dao.insert(LoginAccountRow(profile.id, email, credential.salt, credential.passwordHash, credential.iterations))
        true
    }

    @Synchronized override fun localAccount(email: String): LocalAccountCredential? =
        dao.localAccount(email)?.let { LocalAccountCredential(it.profileId, it.salt, it.passwordHash, it.iterations) }

    @Synchronized override fun updateConsent(id: String, consent: Consent) {
        require(!consent.rawData || consent.trainingData)
        transaction {
            val updated = requireProfile(id).copy(consent = consent)
            dao.update(ProfileRow(id, json.toJson(updated)))
            if (!consent.rawData) dao.clearRaw(id)
        }
    }

    @Synchronized override fun saveCalibration(calibration: Calibration) {
        require(requireProfile(calibration.profileId).consent.trainingData)
        require(calibration.mvc.keys == calibration.config.channels.map { it.id }.toSet())
        require(calibration.mvc.values.all { it.isFinite() && it > calibration.config.noiseFloor })
        require(calibration.expiresAtMs > calibration.createdAtMs)
        dao.insert(calibration.row())
    }

    @Synchronized override fun calibrations(profileId: String): List<Calibration> =
        dao.calibrations(profileId).map { json.fromJson(it.payload, Calibration::class.java) }

    @Synchronized override fun createSession(session: WorkoutSession) {
        transaction {
            val profile = requireProfile(session.profileId)
            require(profile.consent.trainingData && (!session.retainRaw || profile.consent.rawData))
            require(session.status == SessionStatus.RECORDING && session.endedAtMs == null && session.repetitions == 0)
            require(session.calibration.profileId == session.profileId)
            require(calibrations(session.profileId).any { it == session.calibration })
            require(sessions(session.profileId).none { it.status == SessionStatus.RECORDING })
            dao.insert(session.row())
        }
    }

    @Synchronized override fun session(id: String): WorkoutSession? =
        dao.session(id)?.let { json.fromJson(it.payload, WorkoutSession::class.java) }

    @Synchronized override fun sessions(profileId: String): List<WorkoutSession> =
        dao.sessions(profileId).map { json.fromJson(it.payload, WorkoutSession::class.java) }

    @Synchronized override fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?) {
        transaction {
            val old = requireNotNull(session(session.id))
            require(old.status == SessionStatus.RECORDING && repetition.sessionId == session.id)
            require(repetition.number == old.repetitions + 1 && session == old.copy(repetitions = repetition.number))
            require(raw == null || (session.retainRaw && requireProfile(session.profileId).consent.rawData))
            require(raw == null || raw.repetitionId == repetition.id)
            dao.insert(repetition.row())
            if (raw != null) writeRaw(raw, session.startedAtMs)
            dao.update(session.row())
        }
    }

    private fun writeRaw(raw: RawChunk, createdAtMs: Long) {
        raw.frames.forEachIndexed { index, batch ->
            // A bounded SQLite row avoids Android CursorWindow failures for large recordings.
            val payload = json.toJson(batch).encodeToByteArray()
            val rows = (payload.indices step RAW_PART_SIZE).mapIndexed { part, start ->
                RawFrameRow(raw.repetitionId, index, part, createdAtMs,
                    payload.copyOfRange(start, minOf(start + RAW_PART_SIZE, payload.size)))
            }
            dao.insertRaw(rows)
        }
    }

    @Synchronized override fun updatePrediction(repetitionId: String, prediction: Prediction) {
        val row = dao.repetition(repetitionId) ?: return
        dao.update(json.fromJson(row.payload, Repetition::class.java).copy(prediction = prediction).row())
    }

    @Synchronized override fun labelRepetition(profileId: String, repetitionId: String, label: ReferenceLabel) {
        val row = requireNotNull(dao.repetition(repetitionId)) { "Repetition not found" }
        require(session(row.sessionId)?.profileId == profileId) { "Repetition does not belong to profile" }
        require(label.label.isNotBlank() && label.label.length <= 128 && label.source.isNotBlank() && label.source.length <= 128)
        dao.update(json.fromJson(row.payload, Repetition::class.java).copy(referenceLabel = label).row())
    }

    @Synchronized override fun updateSession(session: WorkoutSession) {
        val old = requireNotNull(session(session.id))
        require(old.profileId == session.profileId && old.startedAtMs == session.startedAtMs)
        require(old.source == session.source)
        require(old.exercise == session.exercise && old.calibration == session.calibration && old.retainRaw == session.retainRaw)
        require(old.status == SessionStatus.RECORDING || old == session)
        dao.update(session.row())
    }

    @Synchronized override fun repetitions(sessionId: String): List<Repetition> =
        dao.repetitions(sessionId).map { json.fromJson(it.payload, Repetition::class.java) }

    @Synchronized override fun deleteSession(profileId: String, sessionId: String) {
        require(dao.deleteSession(sessionId, profileId) == 1) { "Session does not belong to profile" }
    }

    @Synchronized override fun deleteProfile(id: String) = dao.deleteProfile(id)
    @Synchronized override fun clearRaw(profileId: String) = dao.clearRaw(profileId)

    @Synchronized override fun applyRetention(nowMs: Long, policy: RetentionPolicy) {
        transaction {
            dao.expireSessions(nowMs - policy.sessionDays * DAY_MS)
            dao.expireRaw(nowMs - policy.rawDays * DAY_MS)
            dao.expireCalibrations(nowMs)
        }
    }

    @Synchronized override fun recoverInterrupted(nowMs: Long) {
        transaction {
            for (row in dao.openSessions()) {
                val session = json.fromJson(row.payload, WorkoutSession::class.java)
                dao.update(session.copy(status = SessionStatus.INTERRUPTED, endedAtMs = maxOf(nowMs, session.startedAtMs)).row())
            }
            for (profile in profiles()) for (session in sessions(profile.id)) {
                for (rep in repetitions(session.id)) if (rep.prediction.status == EvaluationStatus.PENDING) {
                    updatePrediction(rep.id, Prediction(EvaluationStatus.FAILED, rep.prediction.modelVersion))
                }
            }
        }
    }

    @Synchronized override fun exportProfile(profileId: String, nowMs: Long, includeRaw: Boolean): ProfileExport = transaction {
        val profile = requireProfile(profileId)
        val sessions = sessions(profileId)
        val repetitions = sessions.flatMap { repetitions(it.id) }
        val raw = if (includeRaw) repetitions.mapNotNull { rep ->
            val rows = dao.rawFrames(rep.id)
            if (rows.isEmpty()) null else RawChunk(rep.id, rows.groupBy { it.batchIndex }.values.map { parts ->
                val payload = ByteArray(parts.sumOf { it.payload.size })
                var offset = 0
                for (part in parts) {
                    part.payload.copyInto(payload, offset)
                    offset += part.payload.size
                }
                json.fromJson(payload.decodeToString(), SensorBatch::class.java)
            })
        } else emptyList()
        ProfileExport(exportedAtMs = nowMs, profile = profile, calibrations = calibrations(profileId),
            sessions = sessions, repetitions = repetitions, raw = raw)
    }

    /** The flag commits with every imported record. A failed or interrupted copy can be retried. */
    @Synchronized fun importLegacy(read: ((ProfileExport) -> Unit) -> Unit) {
        transaction {
            if (dao.hasFlag(LEGACY_IMPORT)) return@transaction
            read { export ->
                val p = export.profile
                dao.insert(ProfileRow(p.id, json.toJson(p)))
                for (calibration in export.calibrations) dao.insert(calibration.row())
                for (session in export.sessions) dao.insert(session.row())
                for (rep in export.repetitions) dao.insert(rep.row())
                val started = export.sessions.associate { it.id to it.startedAtMs }
                val sessionsByRep = export.repetitions.associate { it.id to it.sessionId }
                if (p.consent.trainingData && p.consent.rawData) {
                    for (raw in export.raw) writeRaw(raw, started.getValue(sessionsByRep.getValue(raw.repetitionId)))
                }
            }
            dao.insertFlag(StorageFlag(LEGACY_IMPORT))
        }
    }

    @Synchronized fun legacyImported(): Boolean = dao.hasFlag(LEGACY_IMPORT)

    @Synchronized override fun close() {
        try { database.close() } finally { passphrase.fill(0) }
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val RAW_PART_SIZE = 128 * 1024
        const val LEGACY_IMPORT = "legacy-record-encrypted-sqlite-v1"
    }
}
