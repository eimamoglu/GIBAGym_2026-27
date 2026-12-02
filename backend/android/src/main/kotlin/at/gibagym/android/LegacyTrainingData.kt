package at.gibagym.android

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import at.gibagym.core.Calibration
import at.gibagym.core.Profile
import at.gibagym.core.ProfileExport
import at.gibagym.core.RawChunk
import at.gibagym.core.Repetition
import at.gibagym.core.WorkoutSession
import at.gibagym.storage.RecordCipher
import com.google.gson.Gson
import java.io.File
import javax.crypto.SecretKey

/** Reads the original payload-encrypted schema without altering it during transfer. */
internal class LegacyTrainingData(file: File, key: SecretKey) : AutoCloseable {
    private val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) {
        // Preserve the original bytes if verification fails.
    }
    private val cipher = RecordCipher(key)
    private val json = Gson()
    private val databaseId: String

    init {
        try {
            check(db.version == 1) { "Cannot transfer this legacy database schema" }
            databaseId = db.rawQuery("SELECT id, payload FROM metadata", null).use { c ->
                check(c.moveToFirst()) { "Legacy database metadata is missing" }
                val id = c.getString(0)
                val sentinel = cipher.decrypt(c.getBlob(1), "metadata|$id")
                check(sentinel.decodeToString() == "GIBAGym/schema/1" && c.count == 1)
                id
            }
        } catch (error: Throwable) {
            db.close()
            throw error
        }
    }

    fun profiles(): Sequence<ProfileExport> {
        val ids = db.rawQuery("SELECT id FROM profiles ORDER BY id", null).use { c -> c.rows { it.getString(0) } }
        return ids.asSequence().map { id ->
            val p = db.rawQuery("SELECT payload FROM profiles WHERE id = ?", arrayOf(id)).use { c ->
                check(c.moveToFirst())
                read(c.getBlob(0), "$databaseId|profile|$id", Profile::class.java)
            }
            ProfileExport(exportedAtMs = 0, profile = p,
                calibrations = records(id, "calibration", Calibration::class.java),
                sessions = records(id, "session", WorkoutSession::class.java),
                repetitions = records(id, "rep", Repetition::class.java),
                raw = records(id, "raw", RawChunk::class.java))
        }
    }

    private data class Record(val id: String, val parent: String?, val createdAt: Long, val size: Int)

    private fun <T> records(owner: String, kind: String, type: Class<T>): List<T> {
        val rows = db.rawQuery("SELECT id, parent, created_ms, length(payload) FROM records WHERE owner = ? AND kind = ? ORDER BY created_ms, id",
            arrayOf(owner, kind)).use { c -> c.rows { Record(it.getString(0), it.getString(1), it.getLong(2), it.getInt(3)) } }
        return rows.map { row ->
            // Raw repetition rows in the legacy format could exceed the Android cursor limit.
            val payload = ByteArray(row.size)
            for (offset in payload.indices step LEGACY_CHUNK_SIZE) {
                db.rawQuery("SELECT substr(payload, ?, ?) FROM records WHERE id = ?",
                    arrayOf((offset + 1).toString(), LEGACY_CHUNK_SIZE.toString(), row.id)).use { c ->
                    check(c.moveToFirst())
                    val chunk = c.getBlob(0)
                    check(chunk.size == minOf(payload.size - offset, LEGACY_CHUNK_SIZE))
                    chunk.copyInto(payload, offset)
                }
            }
            read(payload, "$databaseId|1|$kind|${row.id}|$owner|${row.parent.orEmpty()}|${row.createdAt}", type)
        }
    }

    private fun <T> read(payload: ByteArray, aad: String, type: Class<T>): T {
        val plain = cipher.decrypt(payload, aad)
        return try { json.fromJson(plain.decodeToString(), type) } finally { plain.fill(0) }
    }

    private fun <T> Cursor.rows(read: (Cursor) -> T): List<T> = buildList {
        while (moveToNext()) add(read(this@rows))
    }

    override fun close() = db.close()

    private companion object {
        const val LEGACY_CHUNK_SIZE = 512 * 1024
    }
}
