package com.homycdev.baton.data.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts device tokens at rest with an AES-256-GCM key that never leaves the Android Keystore.
 * Blob format: `v1:` + base64(ivLength · iv · ciphertext+tag).
 *
 * The key is not bound to user authentication or device unlock, so the background connection can
 * reconnect while the phone is locked. If the key is gone (app data partially restored, Keystore
 * reset), [decrypt] returns null and the machine asks to be paired again.
 * Call from a background thread: Keystore operations can take tens of milliseconds.
 */
internal class TokenCipher(private val alias: String = DEFAULT_ALIAS) {

    /** Throws [GeneralSecurityException] / [java.io.IOException] if the Keystore is unusable. */
    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyForEncryption())
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val blob = ByteArray(1 + iv.size + sealed.size)
        blob[0] = iv.size.toByte()
        iv.copyInto(blob, 1)
        sealed.copyInto(blob, 1 + iv.size)
        return PREFIX + Base64.getEncoder().encodeToString(blob)
    }

    /** The token, or null if the blob can't be decrypted (missing/invalidated key, corruption). */
    fun decrypt(blob: String): String? {
        if (!blob.startsWith(PREFIX)) return null
        return try {
            val bytes = Base64.getDecoder().decode(blob.substring(PREFIX.length))
            val ivLength = bytes.firstOrNull()?.toInt() ?: return null
            if (ivLength !in 12..16 || bytes.size <= 1 + ivLength) return null
            val iv = bytes.copyOfRange(1, 1 + ivLength)
            val sealed = bytes.copyOfRange(1 + ivLength, bytes.size)
            val key = existingKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "Token decryption failed: ${e.javaClass.simpleName}")
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Token blob is malformed")
            null
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Keystore unavailable: ${e.message}")
            null
        } catch (e: java.security.ProviderException) {
            Log.w(TAG, "Keystore provider failed: ${e.message}")
            null
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    /**
     * The existing key, or a new one if none exists. Keystore errors propagate (never replace a
     * key that merely failed to load: that would orphan every other stored token); only a key that
     * exists but can't be recovered is replaced, since nothing can be decrypted with it anyway.
     */
    private fun keyForEncryption(): SecretKey {
        val store = keyStore()
        return try {
            (store.getKey(alias, null) as? SecretKey) ?: createKey()
        } catch (e: java.security.UnrecoverableKeyException) {
            Log.w(TAG, "Replacing unrecoverable token key")
            store.deleteEntry(alias)
            createKey()
        }
    }

    private fun existingKey(): SecretKey? = try {
        keyStore().getKey(alias, null) as? SecretKey
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "Keystore key unavailable: ${e.javaClass.simpleName}")
        null
    } catch (e: java.io.IOException) {
        Log.w(TAG, "Keystore unavailable: ${e.message}")
        null
    }

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "BatonTokenCipher"
        const val DEFAULT_ALIAS = "baton.device-token.v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val PREFIX = "v1:"
    }
}
