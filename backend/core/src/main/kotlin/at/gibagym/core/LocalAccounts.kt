package at.gibagym.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class LocalAccountCredential(
    val profileId: String,
    val salt: ByteArray,
    val passwordHash: ByteArray,
    val iterations: Int,
)

/** Storage capability for a backend that supports local accounts. */
interface LocalAccountStore {
    /** Creates the profile and credentials atomically. Returns false if the email is taken. */
    fun createLocalAccount(email: String, profile: Profile, credential: LocalAccountCredential): Boolean
    fun localAccount(email: String): LocalAccountCredential?
}

internal object LocalPasswords {
    private const val ITERATIONS = 600_000
    private const val MIN_LENGTH = 15
    private const val MAX_LENGTH = 128
    private val random = SecureRandom()
    private val emailPattern = Regex("[^\\s@\\p{Cntrl}]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)+")

    fun normalizedEmail(email: String): String? =
        email.trim().lowercase(Locale.ROOT).takeIf { it.length <= 254 && emailPattern.matches(it) }

    fun validLength(password: CharArray): Boolean =
        password.size <= MAX_LENGTH * 2 && Character.codePointCount(password, 0, password.size) in MIN_LENGTH..MAX_LENGTH

    fun create(profileId: String, password: CharArray): LocalAccountCredential {
        val salt = ByteArray(16).also(random::nextBytes)
        return LocalAccountCredential(profileId, salt, hash(password, salt, ITERATIONS), ITERATIONS)
    }

    fun matches(password: CharArray, credential: LocalAccountCredential?): Boolean {
        // Run the same amount of password hashing for an email without a local account.
        val candidate = hash(password, credential?.salt ?: ByteArray(16), credential?.iterations ?: ITERATIONS)
        return try {
            credential != null && MessageDigest.isEqual(credential.passwordHash, candidate)
        } finally {
            candidate.fill(0)
        }
    }

    private fun hash(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
