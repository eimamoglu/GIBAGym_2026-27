package at.gibagym.storage

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM payload encryption. Fresh provider-generated 96-bit IV for every record update. */
class RecordCipher(private val key: SecretKey) {
    init {
        require(key.algorithm == "AES")
        require(key.encoded == null || key.encoded.size == 32) { "AES-256 key required" }
    }
    fun encrypt(plaintext: ByteArray, aad: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plaintext)
    }
    fun decrypt(envelope: ByteArray, aad: String): ByteArray {
        if (envelope.size < 29 || envelope[0] != 1.toByte()) throw GeneralSecurityException("Invalid encrypted record")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.copyOfRange(1, 13)))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(envelope, 13, envelope.size - 13)
    }
}
