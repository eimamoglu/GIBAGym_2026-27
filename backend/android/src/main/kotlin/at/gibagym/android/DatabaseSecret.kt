package at.gibagym.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The SQLCipher passphrase is random and stored only in authenticated, wrapped form. */
internal object DatabaseSecret {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val WRAPPING_ALIAS = "at.gibagym.training.sqlcipher.wrap.v1"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12
    private const val KEY_SIZE = 32
    private const val TAG_SIZE = 16
    private const val VERSION: Byte = 1

    fun keystore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    fun load(databaseFile: File, keyFile: File): ByteArray {
        val storage = AtomicFile(keyFile)
        val store = keystore()
        val wrapped = try {
            storage.readFully()
        } catch (failure: java.io.FileNotFoundException) {
            check(!databaseFile.exists() && !keyFile.exists()) {
                "Encrypted database exists but its wrapped key is missing. The database was preserved."
            }
            null
        }
        val existingKey = store.getKey(WRAPPING_ALIAS, null) as? SecretKey
        if (wrapped != null) {
            check(existingKey != null) { "The Android Keystore key is unavailable. The database was preserved." }
            check(wrapped.size == 1 + IV_SIZE + KEY_SIZE + TAG_SIZE && wrapped[0] == VERSION) {
                "Unsupported wrapped database key format. The database was preserved."
            }
            val cipher = Cipher.getInstance(CIPHER).apply {
                init(Cipher.DECRYPT_MODE, existingKey, GCMParameterSpec(128, wrapped, 1, IV_SIZE))
                updateAAD(WRAPPING_ALIAS.encodeToByteArray())
            }
            val secret = cipher.doFinal(wrapped, 1 + IV_SIZE, KEY_SIZE + TAG_SIZE)
            return try { Base64.encode(secret, Base64.NO_WRAP) } finally { secret.fill(0) }
        }

        val key = existingKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(WRAPPING_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
        val secret = ByteArray(KEY_SIZE).also(SecureRandom()::nextBytes)
        try {
            val cipher = Cipher.getInstance(CIPHER).apply {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD(WRAPPING_ALIAS.encodeToByteArray())
            }
            check(cipher.iv.size == IV_SIZE)
            val envelope = byteArrayOf(VERSION) + cipher.iv + cipher.doFinal(secret)
            val stream = storage.startWrite()
            try {
                stream.write(envelope)
                storage.finishWrite(stream)
            } catch (failure: Throwable) {
                storage.failWrite(stream)
                throw failure
            }
            check(storage.readFully().contentEquals(envelope)) { "Could not persist the wrapped database key" }
            return Base64.encode(secret, Base64.NO_WRAP)
        } finally {
            secret.fill(0)
        }
    }
}
