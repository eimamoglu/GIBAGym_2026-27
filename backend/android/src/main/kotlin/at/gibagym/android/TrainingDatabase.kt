package at.gibagym.android

import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update

@Entity(tableName = "profiles")
internal data class ProfileRow(@PrimaryKey val id: String, val payload: String)

@Entity(
    tableName = "login_accounts",
    foreignKeys = [ForeignKey(ProfileRow::class, ["id"], ["profileId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("email", unique = true)],
)
internal data class LoginAccountRow(
    @PrimaryKey val profileId: String,
    val email: String,
    val salt: ByteArray,
    val passwordHash: ByteArray,
    val iterations: Int,
)

@Entity(
    tableName = "calibrations",
    foreignKeys = [ForeignKey(ProfileRow::class, ["id"], ["profileId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("profileId", "createdAtMs"), Index("expiresAtMs")],
)
internal data class CalibrationRow(
    @PrimaryKey val id: String,
    val profileId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val payload: String,
)

@Entity(
    tableName = "sessions",
    foreignKeys = [ForeignKey(ProfileRow::class, ["id"], ["profileId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("profileId", "startedAtMs"), Index("endedAtMs")],
)
internal data class SessionRow(
    @PrimaryKey val id: String,
    val profileId: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val payload: String,
)

@Entity(
    tableName = "repetitions",
    foreignKeys = [ForeignKey(SessionRow::class, ["id"], ["sessionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("sessionId", "number", unique = true)],
)
internal data class RepetitionRow(
    @PrimaryKey val id: String,
    val sessionId: String,
    val number: Int,
    val payload: String,
)

@Entity(
    tableName = "raw_frames",
    primaryKeys = ["repetitionId", "batchIndex", "partIndex"],
    foreignKeys = [ForeignKey(RepetitionRow::class, ["id"], ["repetitionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("createdAtMs")],
)
internal data class RawFrameRow(
    val repetitionId: String,
    val batchIndex: Int,
    val partIndex: Int,
    val createdAtMs: Long,
    val payload: ByteArray,
)

@Entity(tableName = "storage_flags")
internal data class StorageFlag(@PrimaryKey val name: String)

@Dao
internal interface TrainingDao {
    @Insert fun insert(row: ProfileRow)
    @Insert fun insert(row: LoginAccountRow)
    @Insert fun insert(row: CalibrationRow)
    @Insert fun insert(row: SessionRow)
    @Insert fun insert(row: RepetitionRow)
    @Insert fun insertRaw(rows: List<RawFrameRow>)
    @Insert fun insertFlag(row: StorageFlag)
    @Update fun update(row: ProfileRow)
    @Update fun update(row: SessionRow)
    @Update fun update(row: RepetitionRow)

    @Query("SELECT * FROM profiles WHERE id = :id") fun profile(id: String): ProfileRow?
    @Query("SELECT * FROM profiles ORDER BY id") fun profiles(): List<ProfileRow>
    @Query("SELECT * FROM login_accounts WHERE email = :email") fun localAccount(email: String): LoginAccountRow?
    @Query("SELECT * FROM calibrations WHERE profileId = :id ORDER BY createdAtMs, id")
    fun calibrations(id: String): List<CalibrationRow>
    @Query("SELECT * FROM sessions WHERE id = :id") fun session(id: String): SessionRow?
    @Query("SELECT * FROM sessions WHERE profileId = :id ORDER BY startedAtMs, id")
    fun sessions(id: String): List<SessionRow>
    @Query("SELECT * FROM sessions WHERE endedAtMs IS NULL") fun openSessions(): List<SessionRow>
    @Query("SELECT * FROM repetitions WHERE id = :id") fun repetition(id: String): RepetitionRow?
    @Query("SELECT * FROM repetitions WHERE sessionId = :id ORDER BY number")
    fun repetitions(id: String): List<RepetitionRow>
    @Query("SELECT * FROM raw_frames WHERE repetitionId = :id ORDER BY batchIndex, partIndex")
    fun rawFrames(id: String): List<RawFrameRow>
    @Query("SELECT EXISTS(SELECT 1 FROM storage_flags WHERE name = :name)") fun hasFlag(name: String): Boolean

    @Query("DELETE FROM profiles WHERE id = :id") fun deleteProfile(id: String)
    @Query("DELETE FROM sessions WHERE id = :id AND profileId = :owner")
    fun deleteSession(id: String, owner: String): Int
    @Query("DELETE FROM sessions WHERE endedAtMs < :cutoff") fun expireSessions(cutoff: Long)
    @Query("DELETE FROM calibrations WHERE expiresAtMs < :now") fun expireCalibrations(now: Long)
    @Query("DELETE FROM raw_frames WHERE createdAtMs < :cutoff") fun expireRaw(cutoff: Long)
    @Query("""DELETE FROM raw_frames WHERE repetitionId IN (
        SELECT repetitions.id FROM repetitions JOIN sessions ON sessions.id = repetitions.sessionId
        WHERE sessions.profileId = :owner
    )""")
    fun clearRaw(owner: String)
}

@Database(
    entities = [ProfileRow::class, LoginAccountRow::class, CalibrationRow::class, SessionRow::class,
        RepetitionRow::class, RawFrameRow::class, StorageFlag::class],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
internal abstract class TrainingDatabase : RoomDatabase() {
    internal abstract fun trainingDao(): TrainingDao
}
