package at.gibagym.storage

import at.gibagym.core.*
import com.google.gson.Gson
import com.google.gson.GsonBuilder

/** Sensitive payloads are encrypted before SQLite sees them. Routing UUIDs/timestamps stay visible. */
class EncryptedTrainingRepository(
    private val db: SqlDatabase,
    private val cipher: RecordCipher,
) : TrainingRepository {
    private val json: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val dbId: String
    private var closed = false
    init {
        db.execute("PRAGMA foreign_keys = ON")
        db.execute("PRAGMA secure_delete = ON")
        db.execute("PRAGMA journal_mode = DELETE")
        db.execute("PRAGMA temp_store = MEMORY")
        db.execute("PRAGMA busy_timeout = 5000")
        val version = db.query("PRAGMA user_version").single().long("user_version")
        require(version in 0..1) { "Unsupported database schema; no destructive fallback" }
        if (version == 0L) {
            db.transaction {
                db.execute("CREATE TABLE metadata (id TEXT PRIMARY KEY, payload BLOB NOT NULL)")
                db.execute("CREATE TABLE profiles (id TEXT PRIMARY KEY, payload BLOB NOT NULL)")
                db.execute("""CREATE TABLE records (
                    id TEXT PRIMARY KEY,
                    owner TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
                    kind TEXT NOT NULL CHECK(kind IN ('calibration','session','rep','raw')),
                    parent TEXT REFERENCES records(id) ON DELETE CASCADE,
                    created_ms INTEGER NOT NULL,
                    payload BLOB NOT NULL
                )""")
                db.execute("CREATE INDEX records_owner_kind ON records(owner, kind, created_ms)")
                db.execute("CREATE INDEX records_parent ON records(parent)")
                val id = newId()
                db.execute("INSERT INTO metadata VALUES (?, ?)", listOf(id,
                    cipher.encrypt("GIBAGym/schema/1".toByteArray(), "metadata|$id")))
                db.execute("PRAGMA user_version = 1")
            }
        }
        val sentinel = db.query("SELECT * FROM metadata").single()
        dbId = sentinel.text("id")
        check(String(cipher.decrypt(sentinel.bytes("payload"), "metadata|$dbId"), Charsets.UTF_8) == "GIBAGym/schema/1")
    }
    private fun checkOpen() { check(!closed) { "Repository closed" } }
    private fun aad(id: String, owner: String, kind: String, parent: String?, created: Long) =
        "$dbId|1|$kind|$id|$owner|${parent.orEmpty()}|$created"
    private fun encode(value: Any, aad: String) = cipher.encrypt(json.toJson(value).toByteArray(Charsets.UTF_8), aad)
    private fun <T> decode(row: SqlRow, type: Class<T>): T {
        val aad = aad(row.text("id"), row.text("owner"), row.text("kind"), row.nullableText("parent"), row.long("created_ms"))
        val plain = cipher.decrypt(row.bytes("payload"), aad)
        return try { json.fromJson(String(plain, Charsets.UTF_8), type) } finally { plain.fill(0) }
    }
    private fun put(id: String, owner: String, kind: String, parent: String?, created: Long, value: Any, update: Boolean = false) {
        checkOpen()
        val bytes = encode(value, aad(id, owner, kind, parent, created))
        if (update) db.execute("UPDATE records SET payload = ? WHERE id = ?", listOf(bytes, id))
        else db.execute("INSERT INTO records(id,owner,kind,parent,created_ms,payload) VALUES(?,?,?,?,?,?)",
            listOf(id, owner, kind, parent, created, bytes))
    }
    private fun rows(owner: String, kind: String) = db.query("SELECT * FROM records WHERE owner = ? AND kind = ? ORDER BY created_ms, id", listOf(owner, kind))
    private fun row(id: String, kind: String): SqlRow? = db.query("SELECT * FROM records WHERE id = ? AND kind = ?", listOf(id, kind)).singleOrNull()
    private fun requiredProfile(id: String) = requireNotNull(profile(id)) { "Profile not found" }
    @Synchronized override fun createProfile(profile: Profile) {
        checkOpen()
        require(profile.consent.trainingData)
        db.execute("INSERT INTO profiles(id,payload) VALUES (?,?)", listOf(profile.id, encode(profile, "$dbId|profile|${profile.id}")))
    }
    @Synchronized override fun profile(id: String): Profile? {
        checkOpen()
        val row = db.query("SELECT * FROM profiles WHERE id = ?", listOf(id)).singleOrNull() ?: return null
        val plain = cipher.decrypt(row.bytes("payload"), "$dbId|profile|$id")
        return try { json.fromJson(String(plain, Charsets.UTF_8), Profile::class.java) } finally { plain.fill(0) }
    }
    @Synchronized override fun profiles(): List<Profile> {
        checkOpen()
        return db.query("SELECT id FROM profiles ORDER BY id").map { requiredProfile(it.text("id")) }
    }
    @Synchronized override fun updateConsent(id: String, consent: Consent) {
        val updated = requiredProfile(id).copy(consent = consent)
        require(!consent.rawData || consent.trainingData)
        db.transaction {
            db.execute("UPDATE profiles SET payload = ? WHERE id = ?", listOf(encode(updated, "$dbId|profile|$id"), id))
            if (!consent.rawData) db.execute("DELETE FROM records WHERE owner = ? AND kind = 'raw'", listOf(id))
        }
    }
    @Synchronized override fun saveCalibration(calibration: Calibration) {
        require(requiredProfile(calibration.profileId).consent.trainingData)
        require(calibration.mvc.keys == calibration.config.channels.map { it.id }.toSet())
        require(calibration.mvc.values.all { it.isFinite() && it > calibration.config.noiseFloor })
        require(calibration.expiresAtMs > calibration.createdAtMs)
        put(calibration.id, calibration.profileId, "calibration", null, calibration.createdAtMs, calibration)
    }
    @Synchronized override fun calibrations(profileId: String): List<Calibration> {
        checkOpen()
        return rows(profileId, "calibration").map { decode(it, Calibration::class.java) }
    }
    @Synchronized override fun createSession(session: WorkoutSession) {
        val p = requiredProfile(session.profileId)
        require(p.consent.trainingData && (!session.retainRaw || p.consent.rawData))
        require(session.calibration.profileId == session.profileId)
        require(calibrations(session.profileId).any { it == session.calibration })
        require(sessions(session.profileId).none { it.status == SessionStatus.RECORDING })
        put(session.id, session.profileId, "session", null, session.startedAtMs, session)
    }
    @Synchronized override fun session(id: String): WorkoutSession? {
        checkOpen()
        return row(id, "session")?.let { decode(it, WorkoutSession::class.java) }
    }
    @Synchronized override fun sessions(profileId: String): List<WorkoutSession> {
        checkOpen()
        return rows(profileId, "session").map { decode(it, WorkoutSession::class.java) }
    }
    @Synchronized override fun saveRepetition(session: WorkoutSession, repetition: Repetition, raw: RawChunk?) {
        db.transaction {
            val old = requireNotNull(session(session.id))
            require(old.status == SessionStatus.RECORDING && repetition.sessionId == session.id)
            require(repetition.number == old.repetitions + 1 && session.repetitions == repetition.number)
            require(session == old.copy(repetitions = repetition.number))
            require(raw == null || (session.retainRaw && requiredProfile(session.profileId).consent.rawData))
            put(repetition.id, session.profileId, "rep", session.id, session.startedAtMs, repetition)
            if (raw != null) {
                require(raw.repetitionId == repetition.id)
                put(newId(), session.profileId, "raw", repetition.id, session.startedAtMs, raw)
            }
            updateSession(session)
        }
    }
    @Synchronized override fun updatePrediction(repetitionId: String, prediction: Prediction) {
        checkOpen()
        val r = row(repetitionId, "rep") ?: return
        val value = decode(r, Repetition::class.java).copy(prediction = prediction)
        put(repetitionId, r.text("owner"), "rep", r.nullableText("parent"), r.long("created_ms"), value, true)
    }
    @Synchronized override fun labelRepetition(profileId: String, repetitionId: String, label: ReferenceLabel) {
        checkOpen()
        val r = requireNotNull(row(repetitionId, "rep")) { "Repetition not found" }
        require(r.text("owner") == profileId) { "Repetition does not belong to profile" }
        require(label.label.isNotBlank() && label.label.length <= 128 && label.source.isNotBlank() && label.source.length <= 128)
        val value = decode(r, Repetition::class.java).copy(referenceLabel = label)
        put(repetitionId, profileId, "rep", r.nullableText("parent"), r.long("created_ms"), value, true)
    }
    @Synchronized override fun updateSession(session: WorkoutSession) {
        val old = requireNotNull(session(session.id))
        require(old.profileId == session.profileId && old.startedAtMs == session.startedAtMs)
        require(old.exercise == session.exercise && old.calibration == session.calibration &&
            old.retainRaw == session.retainRaw && old.source == session.source)
        require(old.status == SessionStatus.RECORDING || old == session)
        put(session.id, session.profileId, "session", null, session.startedAtMs, session, true)
    }
    @Synchronized override fun repetitions(sessionId: String): List<Repetition> {
        checkOpen()
        return db.query("SELECT * FROM records WHERE parent = ? AND kind = 'rep'", listOf(sessionId))
            .map { decode(it, Repetition::class.java) }.sortedBy { it.number }
    }
    @Synchronized override fun deleteSession(profileId: String, sessionId: String) {
        checkOpen()
        require(session(sessionId)?.profileId == profileId) { "Session does not belong to profile" }
        db.execute("DELETE FROM records WHERE id = ?", listOf(sessionId))
        db.execute("VACUUM")
    }
    @Synchronized override fun deleteProfile(id: String) {
        checkOpen()
        db.execute("DELETE FROM profiles WHERE id = ?", listOf(id))
        db.execute("VACUUM")
    }
    @Synchronized override fun clearRaw(profileId: String) {
        checkOpen()
        db.execute("DELETE FROM records WHERE owner = ? AND kind = 'raw'", listOf(profileId))
        db.execute("VACUUM")
    }
    @Synchronized override fun applyRetention(nowMs: Long, policy: RetentionPolicy) {
        checkOpen()
        val sessionCutoff = nowMs - policy.sessionDays * 86_400_000L
        val rawCutoff = nowMs - policy.rawDays * 86_400_000L
        db.transaction {
            for (p in profiles()) {
                for (s in sessions(p.id)) {
                    if (s.status != SessionStatus.RECORDING && (s.endedAtMs ?: s.startedAtMs) < sessionCutoff)
                        db.execute("DELETE FROM records WHERE id = ?", listOf(s.id))
                }
                for (c in calibrations(p.id)) if (c.expiresAtMs < nowMs)
                    db.execute("DELETE FROM records WHERE id = ?", listOf(c.id))
            }
            db.execute("DELETE FROM records WHERE kind = 'raw' AND created_ms < ?", listOf(rawCutoff))
        }
        db.execute("VACUUM")
    }
    @Synchronized override fun recoverInterrupted(nowMs: Long) {
        for (p in profiles()) for (s in sessions(p.id)) {
            if (s.status == SessionStatus.RECORDING) updateSession(s.copy(status = SessionStatus.INTERRUPTED, endedAtMs = nowMs))
            for (r in repetitions(s.id)) if (r.prediction.status == EvaluationStatus.PENDING)
                updatePrediction(r.id, Prediction(EvaluationStatus.FAILED, r.prediction.modelVersion))
        }
    }
    @Synchronized override fun exportProfile(profileId: String, nowMs: Long, includeRaw: Boolean): ProfileExport {
        val p = requiredProfile(profileId)
        return ProfileExport(exportedAtMs = nowMs, profile = p, calibrations = calibrations(profileId),
            sessions = sessions(profileId), repetitions = rows(profileId, "rep").map { decode(it, Repetition::class.java) },
            raw = if (includeRaw) rows(profileId, "raw").map { decode(it, RawChunk::class.java) } else emptyList())
    }
    @Synchronized override fun close() { if (!closed) { closed = true; db.close() } }
}
