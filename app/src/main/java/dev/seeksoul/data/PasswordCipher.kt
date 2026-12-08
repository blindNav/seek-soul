package dev.seeksoul.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts the Soulseek password with an AES key kept in the Android Keystore. The key never
 * leaves the device, so an encrypted password restored onto another phone can't be read there:
 * [decrypt] then returns null and the user types the password again.
 */
object PasswordCipher {
    private const val ALIAS = "seeksoul_password_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val VERSION: Byte = 1

    @Volatile private var cache: Pair<String, String>? = null // ciphertext -> plaintext

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    /** Returns "version | iv | ciphertext" as Base64. */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val out = byteArrayOf(VERSION, iv.size.toByte()) + iv + ct
        return Base64.encodeToString(out, Base64.NO_WRAP).also { cache = it to plain }
    }

    /** Null when the data can't be decrypted (e.g. restored from another device). */
    fun decrypt(encoded: String): String? {
        if (encoded.isEmpty()) return ""
        cache?.let { (c, p) -> if (c == encoded) return p }
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            require(raw[0] == VERSION)
            val ivLen = raw[1].toInt()
            val iv = raw.copyOfRange(2, 2 + ivLen)
            val ct = raw.copyOfRange(2 + ivLen, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()?.also { cache = encoded to it }
    }
}
