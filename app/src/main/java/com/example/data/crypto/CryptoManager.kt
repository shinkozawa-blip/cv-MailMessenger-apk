package com.example.data.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedPayload(
    val ciphertextB64: String,
    val ivB64: String
)

/**
 * Hardware-backed Keystore wrapper + ECDH P-256 + HKDF-SHA256 + AES-256-GCM encryption engine.
 * Works across API 24-37+ (since AndroidKeyStore PURPOSE_AGREE_KEY requires API 31+).
 *
 * The user's EC private key is encrypted with an AndroidKeyStore AES-256-GCM master wrapping key
 * and stored strictly in MODE_PRIVATE app storage (backup disabled in AndroidManifest.xml).
 * Only the X.509 public key leaves the device.
 */
class CryptoManager(context: Context, private val userId: String) {

    private val prefs = context.applicationContext.getSharedPreferences(
        "cipher_e2e_keys_$userId",
        Context.MODE_PRIVATE
    )
    private val keystoreAlias = "cipher_wrap_key_$userId"

    @Volatile
    private var cachedKeyPair: KeyPair? = null

    fun ensureKeyPair(): KeyPair {
        cachedKeyPair?.let { return it }
        synchronized(this) {
            cachedKeyPair?.let { return it }
            val loaded = loadWrappedKeyPair()
            if (loaded != null) {
                cachedKeyPair = loaded
                return loaded
            }
            val generated = generateAndStoreKeyPair()
            cachedKeyPair = generated
            return generated
        }
    }

    val publicKeyB64: String
        get() {
            val pub = ensureKeyPair().public
            return Base64.encodeToString(pub.encoded, Base64.NO_WRAP)
        }

    val safetyFingerprint: String
        get() = formatFingerprint(ensureKeyPair().public.encoded)

    fun computeSafetyNumber(peerPublicKeyB64: String): String {
        val myBytes = ensureKeyPair().public.encoded
        val peerBytes = try {
            Base64.decode(peerPublicKeyB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return safetyFingerprint
        }
        val ordered = listOf(myBytes, peerBytes).sortedWith { a, b ->
            val min = minOf(a.size, b.size)
            for (i in 0 until min) {
                val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (diff != 0) return@sortedWith diff
            }
            a.size - b.size
        }
        val digest = MessageDigest.getInstance("SHA-256").run {
            update(ordered[0])
            update(ordered[1])
            digest()
        }
        // Build 12 groups of 5 decimal digits (Signal-style 60-digit safety number)
        val groups = (0 until 12).map { i ->
            val idx = i * 2
            val value = ((digest[idx].toInt() and 0xFF) shl 8) or (digest[idx + 1].toInt() and 0xFF)
            (value % 100000).toString().padStart(5, '0')
        }
        return groups.joinToString(" ")
    }

    fun encryptText(plaintext: String, peerPublicKeyB64: String, conversationId: String): EncryptedPayload {
        val key = deriveSessionKey(peerPublicKeyB64, conversationId)
        return encryptBytes(plaintext.toByteArray(StandardCharsets.UTF_8), key)
    }

    fun decryptText(payload: EncryptedPayload, peerPublicKeyB64: String, conversationId: String): String {
        val key = deriveSessionKey(peerPublicKeyB64, conversationId)
        val plain = decryptBytes(payload, key)
        return String(plain, StandardCharsets.UTF_8)
    }

    fun encryptVoiceBytes(audioBytes: ByteArray, peerPublicKeyB64: String, conversationId: String): EncryptedPayload {
        val key = deriveSessionKey(peerPublicKeyB64, conversationId)
        return encryptBytes(audioBytes, key)
    }

    fun decryptVoiceBytes(payload: EncryptedPayload, peerPublicKeyB64: String, conversationId: String): ByteArray {
        val key = deriveSessionKey(peerPublicKeyB64, conversationId)
        return decryptBytes(payload, key)
    }

    private fun deriveSessionKey(peerPublicKeyB64: String, conversationId: String): SecretKey {
        val myPrivateKey: PrivateKey = ensureKeyPair().private
        val peerBytes = Base64.decode(peerPublicKeyB64, Base64.NO_WRAP)
        val peerPublicKey: PublicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(peerBytes))

        val sharedSecret = KeyAgreement.getInstance("ECDH").run {
            init(myPrivateKey)
            doPhase(peerPublicKey, true)
            generateSecret()
        }

        val salt = MessageDigest.getInstance("SHA-256")
            .digest("cipher-salt:$conversationId".toByteArray(StandardCharsets.UTF_8))
        val info = "cipher-e2e-v1:aes-256-gcm:$conversationId".toByteArray(StandardCharsets.UTF_8)
        val derived = hkdfSha256(sharedSecret, salt, info, 32)
        return SecretKeySpec(derived, "AES")
    }

    private fun encryptBytes(plaintext: ByteArray, key: SecretKey): EncryptedPayload {
        val iv = ByteArray(GCM_IV_LENGTH_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedPayload(
            ciphertextB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP),
            ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        )
    }

    private fun decryptBytes(payload: EncryptedPayload, key: SecretKey): ByteArray {
        val iv = Base64.decode(payload.ivB64, Base64.NO_WRAP)
        val ciphertext = Base64.decode(payload.ciphertextB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outputLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        val okm = mac.doFinal()
        return okm.copyOf(outputLen)
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(keystoreAlias, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            keystoreAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private fun generateAndStoreKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val kp = kpg.generateKeyPair()

        val masterKey = getOrCreateMasterKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey)
        val wrappedPrivate = cipher.doFinal(kp.private.encoded)
        val wrapIv = cipher.iv

        prefs.edit()
            .putString(KEY_PUB_B64, Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP))
            .putString(KEY_PRIV_WRAP_B64, Base64.encodeToString(wrappedPrivate, Base64.NO_WRAP))
            .putString(KEY_PRIV_IV_B64, Base64.encodeToString(wrapIv, Base64.NO_WRAP))
            .apply()
        return kp
    }

    private fun loadWrappedKeyPair(): KeyPair? {
        val pubB64 = prefs.getString(KEY_PUB_B64, null) ?: return null
        val wrappedB64 = prefs.getString(KEY_PRIV_WRAP_B64, null) ?: return null
        val ivB64 = prefs.getString(KEY_PRIV_IV_B64, null) ?: return null
        return try {
            val masterKey = getOrCreateMasterKey()
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val wrapped = Base64.decode(wrappedB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val privBytes = cipher.doFinal(wrapped)
            val pubBytes = Base64.decode(pubB64, Base64.NO_WRAP)

            val kf = KeyFactory.getInstance("EC")
            val pubKey = kf.generatePublic(X509EncodedKeySpec(pubBytes))
            val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(privBytes))
            KeyPair(pubKey, privKey)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val KEY_PUB_B64 = "ec_pub_b64"
        private const val KEY_PRIV_WRAP_B64 = "ec_priv_wrap_b64"
        private const val KEY_PRIV_IV_B64 = "ec_priv_iv_b64"

        fun sha256Hex(input: String): String {
            val normalized = input.trim().lowercase()
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(StandardCharsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun formatFingerprint(publicKeyBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
            return digest.take(12)
                .chunked(2)
                .joinToString(" ") { pair -> pair.joinToString("") { "%02X".format(it) } }
        }
    }
}
