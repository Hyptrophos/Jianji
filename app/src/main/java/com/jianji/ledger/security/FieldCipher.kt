package com.jianji.ledger.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class EncryptionException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

sealed class DecryptResult {
    data class Ok(val value: String) : DecryptResult()
    data class LegacyPlaintext(val value: String) : DecryptResult()
    data class Failed(val rawCiphertext: String) : DecryptResult()
}

interface Base64Codec {
    fun encode(bytes: ByteArray): String
    fun decode(text: String): ByteArray
}

object AndroidBase64Codec : Base64Codec {
    override fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    override fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}

interface WrappedKeyStore {
    fun loadWrappedDek(): String?
    fun saveWrappedDek(wrapped: String)
}

interface StringCipher {
    @Throws(EncryptionException::class)
    fun encrypt(plaintext: String): String

    fun decryptDetailed(stored: String): DecryptResult

    fun decryptOrPlaceholder(stored: String): Pair<String, Boolean> {
        return when (val res = decryptDetailed(stored)) {
            is DecryptResult.Ok -> res.value to false
            is DecryptResult.LegacyPlaintext -> res.value to false
            is DecryptResult.Failed -> CORRUPTED_PLACEHOLDER to true
        }
    }

    companion object {
        const val PREFIX = "ENC_V1:"
        const val PREFIX_V2 = "ENC_V2:"
        const val CORRUPTED_PLACEHOLDER = "[解密异常]"
    }
}

object NoOpCipher : StringCipher {
    override fun encrypt(plaintext: String): String = plaintext
    override fun decryptDetailed(stored: String): DecryptResult = DecryptResult.LegacyPlaintext(stored)
}

/**
 * Pure AES-256-GCM cipher engine with fail-closed encryption and explicit decryption diagnostics.
 */
class AesGcmStringCipher(
    private val keyProvider: () -> SecretKey,
    private val base64: Base64Codec = AndroidBase64Codec,
    private val activePrefix: String = StringCipher.PREFIX
) : StringCipher {

    @Throws(EncryptionException::class)
    override fun encrypt(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        if (plaintext.startsWith(activePrefix)) return plaintext
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            activePrefix + base64.encode(combined)
        } catch (e: Exception) {
            throw EncryptionException("Unable to encrypt sensitive ledger data", e)
        }
    }

    override fun decryptDetailed(stored: String): DecryptResult {
        if (stored.isEmpty()) return DecryptResult.Ok("")
        if (!stored.startsWith(activePrefix)) {
            return DecryptResult.LegacyPlaintext(stored)
        }
        return try {
            val payload = base64.decode(stored.removePrefix(activePrefix))
            if (payload.size <= IV_LENGTH) return DecryptResult.Failed(stored)
            val iv = payload.copyOfRange(0, IV_LENGTH)
            val ciphertext = payload.copyOfRange(IV_LENGTH, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, iv))
            val plain = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            DecryptResult.Ok(plain)
        } catch (_: Exception) {
            DecryptResult.Failed(stored)
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_BITS = 128
    }
}

object AndroidKeystoreCipher : StringCipher {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "jianji_db_field_key_v1"

    private val delegate = AesGcmStringCipher(keyProvider = ::getOrCreateKey)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    @Throws(EncryptionException::class)
    override fun encrypt(plaintext: String): String = delegate.encrypt(plaintext)

    override fun decryptDetailed(stored: String): DecryptResult = delegate.decryptDetailed(stored)
}

/**
 * Envelope encryption: wraps a random AES-256 data key (DEK) using the hardware-backed KEK
 * once per process, then performs fast in-memory AES-256-GCM field operations with ENC_V2:.
 * Backward-compatible with ENC_V1: and legacy plaintext records.
 */
class EnvelopeStringCipher(
    private val kekCipher: StringCipher,
    private val keyStore: WrappedKeyStore,
    private val base64: Base64Codec = AndroidBase64Codec
) : StringCipher {

    private val lock = Any()

    @Volatile
    private var cachedDek: SecretKey? = null

    private val dekEngine = AesGcmStringCipher(
        keyProvider = ::getOrInitDek,
        base64 = base64,
        activePrefix = StringCipher.PREFIX_V2
    )

    private fun getOrInitDek(): SecretKey {
        cachedDek?.let { return it }
        synchronized(lock) {
            cachedDek?.let { return it }
            val existingWrapped = keyStore.loadWrappedDek()
            if (!existingWrapped.isNullOrEmpty()) {
                val unwrapped = when (val res = kekCipher.decryptDetailed(existingWrapped)) {
                    is DecryptResult.Ok -> res.value
                    is DecryptResult.LegacyPlaintext -> res.value
                    is DecryptResult.Failed -> throw EncryptionException("Unable to unwrap data encryption key")
                }
                val rawBytes = try {
                    base64.decode(unwrapped)
                } catch (e: Exception) {
                    throw EncryptionException("Invalid wrapped data encryption key format", e)
                }
                if (rawBytes.size != 32) {
                    throw EncryptionException("Unexpected DEK key length: ${rawBytes.size}")
                }
                return SecretKeySpec(rawBytes, "AES").also { cachedDek = it }
            }

            val rawKey = ByteArray(32)
            SecureRandom().nextBytes(rawKey)
            val encodedDek = base64.encode(rawKey)
            val wrapped = kekCipher.encrypt(encodedDek)
            keyStore.saveWrappedDek(wrapped)
            return SecretKeySpec(rawKey, "AES").also { cachedDek = it }
        }
    }

    @Throws(EncryptionException::class)
    override fun encrypt(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return dekEngine.encrypt(plaintext)
    }

    override fun decryptDetailed(stored: String): DecryptResult {
        if (stored.isEmpty()) return DecryptResult.Ok("")
        return when {
            stored.startsWith(StringCipher.PREFIX_V2) -> {
                try {
                    dekEngine.decryptDetailed(stored)
                } catch (_: Exception) {
                    DecryptResult.Failed(stored)
                }
            }
            stored.startsWith(StringCipher.PREFIX) -> kekCipher.decryptDetailed(stored)
            else -> DecryptResult.LegacyPlaintext(stored)
        }
    }
}

class AndroidEnvelopeCipher(context: Context) : StringCipher {
    private val appCtx = context.applicationContext
    private val metaPrefs = appCtx.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
    private val delegate = EnvelopeStringCipher(
        kekCipher = AndroidKeystoreCipher,
        keyStore = object : WrappedKeyStore {
            override fun loadWrappedDek(): String? = metaPrefs.getString(KEY_WRAPPED_DEK, null)
            override fun saveWrappedDek(wrapped: String) {
                val saved = metaPrefs.edit().putString(KEY_WRAPPED_DEK, wrapped).commit()
                if (!saved) {
                    throw EncryptionException("Failed to persist wrapped data encryption key")
                }
            }
        }
    )

    @Throws(EncryptionException::class)
    override fun encrypt(plaintext: String): String = delegate.encrypt(plaintext)

    override fun decryptDetailed(stored: String): DecryptResult = delegate.decryptDetailed(stored)

    companion object {
        private const val META_PREFS = "jianji_keystore_meta"
        private const val KEY_WRAPPED_DEK = "wrapped_dek_v2"
    }
}
