package com.jianji.ledger

import com.jianji.ledger.security.AesGcmStringCipher
import com.jianji.ledger.security.Base64Codec
import com.jianji.ledger.security.DecryptResult
import com.jianji.ledger.security.EncryptionException
import com.jianji.ledger.security.EnvelopeStringCipher
import com.jianji.ledger.security.StringCipher
import com.jianji.ledger.security.WrappedKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

class FieldCipherTest {

    private val jvmBase64 = object : Base64Codec {
        override fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        override fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
    }

    private fun generateAesKey() =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun encryptRoundTripsAndDetectsTampering() {
        val key = generateAesKey()
        val cipher = AesGcmStringCipher(keyProvider = { key }, base64 = jvmBase64)

        val encrypted = cipher.encrypt("瑞幸咖啡 · 招商银行尾号1234")
        assertTrue(encrypted.startsWith(StringCipher.PREFIX))

        val dec = cipher.decryptDetailed(encrypted)
        assertTrue(dec is DecryptResult.Ok)
        assertEquals("瑞幸咖啡 · 招商银行尾号1234", (dec as DecryptResult.Ok).value)

        val tampered = encrypted.dropLast(4) + "AAAA"
        val failed = cipher.decryptDetailed(tampered)
        assertTrue(failed is DecryptResult.Failed)
        val (placeholder, corruptedFlag) = cipher.decryptOrPlaceholder(tampered)
        assertEquals(StringCipher.CORRUPTED_PLACEHOLDER, placeholder)
        assertTrue(corruptedFlag)
    }

    @Test(expected = EncryptionException::class)
    fun encryptIsFailClosedWhenKeystoreUnavailable() {
        val failingCipher = AesGcmStringCipher(
            keyProvider = { throw IllegalStateException("Keystore locked") },
            base64 = jvmBase64
        )
        failingCipher.encrypt("敏感商户名称")
    }

    @Test
    fun distinguishesLegacyPlaintextFromCorruptedCiphertext() {
        val key = generateAesKey()
        val cipher = AesGcmStringCipher(keyProvider = { key }, base64 = jvmBase64)

        val legacy = cipher.decryptDetailed("星巴克")
        assertTrue(legacy is DecryptResult.LegacyPlaintext)
        assertEquals("星巴克", (legacy as DecryptResult.LegacyPlaintext).value)
    }

    @Test
    fun envelopeCipherCachesDekAndSupportsV1UpgradeCompatibility() {
        val kek = generateAesKey()
        val kekUses = AtomicInteger(0)
        val countingKek = object : StringCipher {
            private val inner = AesGcmStringCipher(keyProvider = { kek }, base64 = jvmBase64)
            override fun encrypt(plaintext: String): String {
                kekUses.incrementAndGet()
                return inner.encrypt(plaintext)
            }

            override fun decryptDetailed(stored: String): DecryptResult {
                kekUses.incrementAndGet()
                return inner.decryptDetailed(stored)
            }
        }

        var persistedWrapped: String? = null
        val store = object : WrappedKeyStore {
            override fun loadWrappedDek(): String? = persistedWrapped
            override fun saveWrappedDek(wrapped: String) {
                persistedWrapped = wrapped
            }
        }

        val env1 = EnvelopeStringCipher(countingKek, store, jvmBase64)
        repeat(50) { idx ->
            val enc = env1.encrypt("商户$idx")
            assertTrue(enc.startsWith(StringCipher.PREFIX_V2))
            val dec = env1.decryptDetailed(enc)
            assertTrue(dec is DecryptResult.Ok)
            assertEquals("商户$idx", (dec as DecryptResult.Ok).value)
        }
        // Keystore KEK should only be called ONCE across 50 encrypt+decrypt pairs
        assertEquals(1, kekUses.get())

        // Simulate app restart with persisted wrapped DEK
        val env2 = EnvelopeStringCipher(countingKek, store, jvmBase64)
        val encBy1 = env1.encrypt("瑞幸咖啡")
        val decBy2 = env2.decryptDetailed(encBy1)
        assertTrue(decBy2 is DecryptResult.Ok)
        assertEquals("瑞幸咖啡", (decBy2 as DecryptResult.Ok).value)

        // Legacy v1.0.1 ENC_V1: record still decrypts via KEK
        val legacyV1 = countingKek.encrypt("老版本密文")
        val decLegacyV1 = env2.decryptDetailed(legacyV1)
        assertTrue(decLegacyV1 is DecryptResult.Ok)
        assertEquals("老版本密文", (decLegacyV1 as DecryptResult.Ok).value)

        // Tampered ENC_V2: returns Failed
        val tamperedV2 = encBy1.dropLast(4) + "ZZZZ"
        assertTrue(env2.decryptDetailed(tamperedV2) is DecryptResult.Failed)
    }

    @Test(expected = EncryptionException::class)
    fun envelopeCipherIsFailClosedWhenKekFails() {
        val brokenKek = object : StringCipher {
            override fun encrypt(plaintext: String): String {
                throw EncryptionException("Hardware keystore unavailable")
            }

            override fun decryptDetailed(stored: String): DecryptResult = DecryptResult.Failed(stored)
        }
        val store = object : WrappedKeyStore {
            override fun loadWrappedDek(): String? = null
            override fun saveWrappedDek(wrapped: String) = Unit
        }
        val env = EnvelopeStringCipher(brokenKek, store, jvmBase64)
        env.encrypt("招商银行尾号1234")
    }
}
