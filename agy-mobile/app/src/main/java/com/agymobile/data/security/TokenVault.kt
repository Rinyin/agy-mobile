package com.agymobile.data.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Contract for secure per-server Bearer token storage.
 * Bearer tokens are NEVER written to Room or plain SharedPreferences.
 */
interface TokenVault {
    fun saveToken(serverId: String, token: String)
    fun getToken(serverId: String): String?
    fun deleteToken(serverId: String)
    fun listServerIds(): Set<String>

    /** Non-secret diagnostic message recorded when decrypting a stored token fails and requires re-pairing. */
    fun getRepairReason(serverId: String): String? = null
}

/**
 * Pure AES-256-GCM crypto helper usable both with AndroidKeyStore SecretKey and JVM unit tests.
 */
object AesGcmCodec {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_LENGTH_BYTES = 12

    fun encrypt(secretKey: SecretKey, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size == IV_LENGTH_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(secretKey: SecretKey, encoded: String): String {
        val combined = Base64.getDecoder().decode(encoded)
        require(combined.size > IV_LENGTH_BYTES) { "Encrypted payload is truncated" }
        val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val plaintext = cipher.doFinal(ciphertext)
        return String(plaintext, StandardCharsets.UTF_8)
    }
}

/**
 * Android Keystore backed AES-256-GCM implementation of [TokenVault].
 */
class AndroidKeystoreTokenVault(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    prefsName: String = DEFAULT_PREFS_NAME
) : TokenVault {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    @Volatile
    private var cachedSecretKey: SecretKey? = null
    private val repairReasons = ConcurrentHashMap<String, String>()

    @Synchronized
    override fun saveToken(serverId: String, token: String) {
        require(serverId.isNotBlank()) { "serverId must not be blank" }
        require(token.isNotBlank()) { "token must not be blank" }
        val encrypted = try {
            AesGcmCodec.encrypt(getOrCreateSecretKey(), token)
        } catch (firstErr: Exception) {
            if (!isRecoverableKeystoreException(firstErr)) throw firstErr
            // First retry with a fresh KeyStore lookup only (do not wipe the shared alias on transient TEE glitches).
            cachedSecretKey = null
            try {
                AesGcmCodec.encrypt(getOrCreateSecretKey(), token)
            } catch (secondErr: Exception) {
                if (!isTerminalKeyInvalidationException(secondErr) && !isTerminalKeyInvalidationException(firstErr)) {
                    throw secondErr
                }
                Log.w(TAG, "Keystore key terminally invalid during token save (${secondErr.javaClass.simpleName}); regenerating alias")
                invalidateAndDeleteKey()
                // Never fall back to plaintext storage; retry once with a freshly generated Keystore key.
                AesGcmCodec.encrypt(getOrCreateSecretKey(), token)
            }
        }
        val persisted = prefs.edit().putString(prefKey(serverId), encrypted).commit()
        check(persisted) { "无法持久化加密后的认证令牌" }
        repairReasons.remove(serverId)
    }

    @Synchronized
    override fun getToken(serverId: String): String? {
        if (serverId.isBlank()) return null
        val encoded = prefs.getString(prefKey(serverId), null) ?: return null
        return try {
            AesGcmCodec.decrypt(getOrCreateSecretKey(), encoded).also {
                repairReasons.remove(serverId)
            }
        } catch (e: Exception) {
            if (isRecoverableKeystoreException(e) || e is IllegalArgumentException) {
                cachedSecretKey = null
                Log.w(TAG, "Stored token decryption failed (${e.javaClass.simpleName}); re-pairing required")
                repairReasons[serverId] = REPAIR_REASON_DECRYPT_FAILED
                null
            } else {
                throw e
            }
        }
    }

    @Synchronized
    override fun deleteToken(serverId: String) {
        if (serverId.isBlank()) return
        prefs.edit().remove(prefKey(serverId)).commit()
        repairReasons.remove(serverId)
    }

    override fun getRepairReason(serverId: String): String? =
        if (serverId.isBlank()) null else repairReasons[serverId]

    @Synchronized
    override fun listServerIds(): Set<String> =
        prefs.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .toSet()

    private fun prefKey(serverId: String): String = "$KEY_PREFIX$serverId"

    private fun getOrCreateSecretKey(): SecretKey {
        cachedSecretKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) {
            cachedSecretKey = existing.secretKey
            return existing.secretKey
        }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey().also { cachedSecretKey = it }
    }

    private fun invalidateAndDeleteKey() {
        cachedSecretKey = null
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        }
    }

    private fun isTerminalKeyInvalidationException(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { cause ->
            cause is KeyPermanentlyInvalidatedException ||
                cause is UnrecoverableKeyException ||
                cause is InvalidKeyException
        }

    private fun isRecoverableKeystoreException(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { cause ->
            cause is AEADBadTagException ||
                cause is KeyPermanentlyInvalidatedException ||
                cause is UnrecoverableKeyException ||
                cause is GeneralSecurityException ||
                cause is ProviderException
        }

    companion object {
        private const val TAG = "AndroidKeystoreVault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "agy_mobile_bridge_token_aes256_gcm"
        private const val DEFAULT_PREFS_NAME = "agy_mobile_token_vault_encrypted"
        private const val KEY_PREFIX = "tok_"
        internal const val REPAIR_REASON_DECRYPT_FAILED = "本地加密凭据已失效，请重新配对"
    }
}
