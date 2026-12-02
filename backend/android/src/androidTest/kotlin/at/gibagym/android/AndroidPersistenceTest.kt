package at.gibagym.android

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import at.gibagym.core.Calibration
import at.gibagym.core.ChannelConfig
import at.gibagym.core.Consent
import at.gibagym.core.Exercise
import at.gibagym.core.GymBackend
import at.gibagym.core.Profile
import at.gibagym.core.SignalConfig
import at.gibagym.core.WorkoutSession
import at.gibagym.core.newId
import at.gibagym.storage.RecordCipher
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class AndroidPersistenceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun reopensEncryptedDatabaseAndRejectsUnrelatedPassphrase() = withDirectory { dir ->
        val profile = profile("RoomTestPseudonym")
        val now = profile.createdAtMs
        val configuration = SignalConfig(200, listOf(ChannelConfig("target", "Target"), ChannelConfig("support", "Support")))
        val calibration = Calibration(profileId = profile.id, createdAtMs = now, expiresAtMs = now + 60_000,
            config = configuration, mvc = mapOf("target" to 2.0, "support" to 1.0), durationMs = 3_000)
        val session = WorkoutSession(profileId = profile.id,
            exercise = Exercise("test", "Test", "target", listOf("support")), calibration = calibration, startedAtMs = now)
        AndroidBackend.openRepository(context, dir).use {
            it.createProfile(profile)
            it.saveCalibration(calibration)
            it.createSession(session)
        }
        val file = File(dir, "training-room.db")
        assertFalse(file.readBytes().decodeToString().contains("SQLite format 3"))
        assertFalse(file.readBytes().decodeToString().contains(profile.pseudonym))
        AndroidBackend.openRepository(context, dir).use {
            assertEquals(profile, it.profile(profile.id))
            assertEquals(calibration, it.calibrations(profile.id).single())
            assertEquals(session, it.session(session.id))
        }
        val wrong = "unrelated passphrase".encodeToByteArray()
        val db = AndroidBackend.buildDatabase(context, file, wrong)
        try {
            val failingOpen = runCatching { db.openHelper.writableDatabase.query("SELECT * FROM profiles").close() }
            assertTrue(failingOpen.isFailure)
        } finally {
            db.close()
            wrong.fill(0)
        }
        AndroidBackend.openRepository(context, dir).use {
            assertEquals(profile, it.profile(profile.id))
            it.deleteProfile(profile.id)
            assertTrue(it.calibrations(profile.id).isEmpty())
            assertEquals(null, it.session(session.id))
        }
    }

    @Test fun legacyReaderTransfersOriginalAuthenticatedRecordsIntoRoom() = withDirectory { dir ->
        val legacy = File(dir, "previous.db")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = RecordCipher(key)
        val databaseId = newId()
        val profile = profile("PreviousPseudonym")
        SQLiteDatabase.openOrCreateDatabase(legacy, null).use { db ->
            db.execSQL("CREATE TABLE metadata (id TEXT PRIMARY KEY, payload BLOB NOT NULL)")
            db.execSQL("CREATE TABLE profiles (id TEXT PRIMARY KEY, payload BLOB NOT NULL)")
            db.execSQL("CREATE TABLE records (id TEXT PRIMARY KEY, owner TEXT, kind TEXT, parent TEXT, created_ms INTEGER, payload BLOB)")
            db.execSQL("INSERT INTO metadata VALUES (?, ?)", arrayOf(databaseId,
                cipher.encrypt("GIBAGym/schema/1".encodeToByteArray(), "metadata|$databaseId")))
            db.execSQL("INSERT INTO profiles VALUES (?, ?)", arrayOf(profile.id,
                cipher.encrypt(Gson().toJson(profile).encodeToByteArray(), "$databaseId|profile|${profile.id}")))
            db.version = 1
        }
        AndroidBackend.openRepository(context, dir).use { repository ->
            repository.importLegacy { insert -> LegacyTrainingData(legacy, key).use { it.profiles().forEach(insert) } }
            repository.importLegacy { error("A second import must not run") }
            assertEquals(profile, repository.profile(profile.id))
        }
        assertTrue(legacy.isFile)
        AndroidBackend.openRepository(context, dir).use { assertEquals(profile, it.profile(profile.id)) }
    }

    @Test fun localLoginPersistsAndProfileDeletionRemovesCredentials() = withDirectory { dir ->
        runBlocking {
            val email = "athlete@example.org"
            val password = "Lange Passwortphrase mit Ö".toCharArray()
            val profile = withBackend(dir) { backend ->
                val registered = checkNotNull(backend.registerLocalAccount("  ATHLETE@EXAMPLE.ORG ", password,
                    pseudonym = "Athlete", consentVersion = "test"))
                assertNull(backend.registerLocalAccount(email, password, "Duplicate", "test"))
                assertEquals(listOf(registered), backend.profiles())
                registered
            }
            val encryptedFile = File(dir, "training-room.db").readBytes().decodeToString()
            assertFalse(encryptedFile.contains(email))
            AndroidBackend.openRepository(context, dir).use {
                val credential = checkNotNull(it.localAccount(email))
                assertEquals(profile.id, credential.profileId)
                assertEquals(16, credential.salt.size)
                assertEquals(32, credential.passwordHash.size)
            }
            withBackend(dir) { backend ->
                assertEquals(profile, backend.loginLocalAccount(email, password))
                assertNull(backend.loginLocalAccount(email, "Falsche Passwortphrase".toCharArray()))
                assertNull(backend.loginLocalAccount("unknown@example.org", password))
                backend.deleteProfile(profile.id)
                assertNull(backend.loginLocalAccount(email, password))
                assertNotNull(backend.registerLocalAccount(email, password, "New athlete", "test"))
            }
        }
    }

    @Test fun migratingRoomVersionOnePreservesProfilesAndSessions() = withDirectory { dir ->
        val original = profile("BeforeLoginMigration")
        val configuration = SignalConfig(200, listOf(ChannelConfig("target", "Target"), ChannelConfig("support", "Support")))
        val calibration = Calibration(profileId = original.id, createdAtMs = original.createdAtMs,
            expiresAtMs = original.createdAtMs + 60_000, config = configuration,
            mvc = mapOf("target" to 2.0, "support" to 1.0), durationMs = 3_000)
        val session = WorkoutSession(profileId = original.id,
            exercise = Exercise("test", "Test", "target", listOf("support")),
            calibration = calibration, startedAtMs = original.createdAtMs)
        AndroidBackend.openRepository(context, dir).use {
            it.createProfile(original)
            it.saveCalibration(calibration)
            it.createSession(session)
        }
        val file = File(dir, "training-room.db")
        val passphrase = DatabaseSecret.load(file, File(dir, "training-room.key"))
        var database: TrainingDatabase? = null
        try {
            database = AndroidBackend.buildDatabase(context, file, passphrase)
            val sqlite = database.openHelper.writableDatabase
            // Recreate schema 1 by reversing the additive change and restoring its Room identity.
            sqlite.execSQL("DROP TABLE login_accounts")
            sqlite.execSQL("UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf("2083c750e2d5b28522fba475e5293e53"))
            sqlite.version = 1
        } finally {
            try { database?.close() } finally { passphrase.fill(0) }
        }
        AndroidBackend.openRepository(context, dir).use {
            assertEquals(original, it.profile(original.id))
            assertEquals(calibration, it.calibrations(original.id).single())
            assertEquals(session, it.session(session.id))
            assertNull(it.localAccount("athlete@example.org"))
        }
    }

    private suspend fun <T> withBackend(dir: File, block: suspend (GymBackend) -> T): T {
        val backend = GymBackend(AndroidBackend.openRepository(context, dir))
        return try { block(backend) } finally { backend.shutdown() }
    }

    private fun profile(name: String) = System.currentTimeMillis().let { now ->
        Profile(pseudonym = name, createdAtMs = now, consent = Consent("test", now, true, false))
    }

    private fun withDirectory(block: (File) -> Unit) {
        val dir = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "gibagym-android-test-").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }
}
