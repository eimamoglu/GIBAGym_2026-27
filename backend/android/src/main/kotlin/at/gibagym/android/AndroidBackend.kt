package at.gibagym.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import at.gibagym.core.GymBackend
import at.gibagym.core.NoClassifier
import at.gibagym.core.RepClassifier
import at.gibagym.core.RetentionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper as CipherOpenHelper
import java.io.File
import javax.crypto.SecretKey

object AndroidBackend {
    private const val LEGACY_ALIAS = "at.gibagym.training.aes256.v1"
    private val opening = Mutex()

    /** Keep one backend per application process. Call shutdown() when its owner ends. */
    suspend fun open(
        context: Context,
        classifier: RepClassifier = NoClassifier,
        retention: RetentionPolicy = RetentionPolicy(),
    ): GymBackend = withContext(Dispatchers.IO) {
        opening.withLock {
            val app = context.applicationContext
            val dir = File(app.noBackupFilesDir, "gibagym").apply { check(mkdirs() || isDirectory) }
            val repository = openRepository(app, dir)
            GymBackend(repository, classifier, retention = retention, requireMeasuredRest = true)
        }
    }

    internal fun openRepository(context: Context, dir: File): RoomTrainingRepository {
        val file = File(dir, "training-room.db")
        val passphrase = DatabaseSecret.load(file, File(dir, "training-room.key"))
        var room: TrainingDatabase? = null
        try {
            val database = buildDatabase(context, file, passphrase)
            room = database
            // Open/verify native encryption and the schema before exposing the repository.
            database.openHelper.writableDatabase.query("PRAGMA cipher_version").use { c ->
                check(c.moveToFirst() && !c.getString(0).isNullOrBlank()) { "SQLCipher is unavailable" }
            }
            val repository = RoomTrainingRepository(database, passphrase)
            migrateLegacy(dir, repository)
            return repository
        } catch (error: Throwable) {
            room?.close()
            passphrase.fill(0)
            throw error
        }
    }

    internal fun buildDatabase(context: Context, file: File, passphrase: ByteArray): TrainingDatabase {
        System.loadLibrary("sqlcipher")
        return Room.databaseBuilder(context, TrainingDatabase::class.java, file.absolutePath)
            .openHelperFactory(SupportSQLiteOpenHelper.Factory { config ->
                val callback = config.callback
                // Zero minimum version and a non-destructive corruption handler prevent
                // the driver from deleting a database during an open or schema error.
                object : CipherOpenHelper(config.context, config.name, passphrase, null,
                    callback.version, 0, { _, _ -> }, null, false) {
                    override fun onConfigure(db: CipherDatabase) = callback.onConfigure(db)
                    override fun onCreate(db: CipherDatabase) = callback.onCreate(db)
                    override fun onOpen(db: CipherDatabase) = callback.onOpen(db)
                    override fun onUpgrade(db: CipherDatabase, from: Int, to: Int) = callback.onUpgrade(db, from, to)
                    override fun onDowngrade(db: CipherDatabase, from: Int, to: Int) = callback.onDowngrade(db, from, to)
                }
            })
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.query("PRAGMA secure_delete = ON").use { c ->
                        check(c.moveToFirst() && c.getInt(0) == 1) { "SQLite secure deletion is unavailable" }
                    }
                    db.query("PRAGMA temp_store = MEMORY").use { c -> c.moveToFirst() }
                }
            })
            .build()
    }

    private fun migrateLegacy(dir: File, repository: RoomTrainingRepository) {
        val legacy = File(dir, "training.db")
        if (!legacy.exists() && !repository.legacyImported()) return
        val store = DatabaseSecret.keystore()
        repository.importLegacy { importProfile ->
            val key = store.getKey(LEGACY_ALIAS, null) as? SecretKey
                ?: error("The previous database key is unavailable. The database was preserved.")
            LegacyTrainingData(legacy, key).use { it.profiles().forEach(importProfile) }
        }
        // The import flag is durable before removing the superseded copy. Profile deletion
        // must not leave a second readable copy of the same personal data on the device.
        SQLiteDatabase.deleteDatabase(legacy)
        check(listOf("", "-journal", "-wal", "-shm").none { File(legacy.path + it).exists() }) {
            "The previous database copy could not be removed. Retry opening after restoring access."
        }
        store.deleteEntry(LEGACY_ALIAS)
    }
}
