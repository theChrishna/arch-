package com.instanthotspot.ble

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure platform crypto (java.security / javax.crypto) for commit-then-reveal
 * P-256 ECDH pairing, HKDF-SHA256 key derivation, and HMAC-SHA256 auth.
 * Zero third-party dependencies.
 */
object BleCrypto {
    private val random = SecureRandom()
    private val curveSpec: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { random.nextBytes(it) }

    fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), random)
        return gen.generateKeyPair()
    }

    fun encodeUncompressedPoint(publicKey: ECPublicKey): ByteArray {
        val x = toFixed32(publicKey.w.affineX)
        val y = toFixed32(publicKey.w.affineY)
        return ByteArray(BleConstants.PUBKEY_X963_LEN).also { out ->
            out[0] = 0x04
            System.arraycopy(x, 0, out, 1, 32)
            System.arraycopy(y, 0, out, 33, 32)
        }
    }

    fun decodeUncompressedPoint(bytes: ByteArray): PublicKey {
        require(bytes.size == BleConstants.PUBKEY_X963_LEN && bytes[0] == 0x04.toByte()) {
            "Invalid P-256 X9.63 public key"
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), curveSpec)
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    fun ecdhSharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublicKey, true)
        return ka.generateSecret()
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    /** RFC 5869 HKDF-SHA256 (single 32-byte output block). */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        return hmacSha256(prk, info, byteArrayOf(0x01))
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun computeCommit(pubPhone: ByteArray, noncePhone: ByteArray): ByteArray =
        sha256("IH-COMMIT-V1".toByteArray(Charsets.UTF_8), pubPhone, noncePhone)

    fun deriveDeviceKey(sharedSecret: ByteArray, noncePhone: ByteArray, nonceMac: ByteArray): ByteArray =
        hkdfSha256(
            ikm = sharedSecret,
            salt = noncePhone + nonceMac,
            info = "IH-KEY-V1".toByteArray(Charsets.UTF_8),
        )

    fun deriveSasCode(
        pubPhone: ByteArray,
        noncePhone: ByteArray,
        pubMac: ByteArray,
        nonceMac: ByteArray,
        sharedSecret: ByteArray,
    ): String {
        val h = sha256(
            "IH-SAS-V1".toByteArray(Charsets.UTF_8),
            pubPhone,
            noncePhone,
            pubMac,
            nonceMac,
            sharedSecret,
        )
        val num = ByteBuffer.wrap(h, 0, 4).int and 0x7FFFFFFF
        return "%06d".format(num % 1_000_000)
    }

    fun pairOkTag(
        deviceKey: ByteArray,
        pubPhone: ByteArray,
        noncePhone: ByteArray,
        pubMac: ByteArray,
        nonceMac: ByteArray,
    ): ByteArray = hmacSha256(
        deviceKey,
        "IH-PAIR-OK-P".toByteArray(Charsets.UTF_8),
        pubPhone,
        noncePhone,
        pubMac,
        nonceMac,
    )

    fun commandTag(deviceKey: ByteArray, cmd: Byte, counterBe: ByteArray, challenge: ByteArray): ByteArray =
        hmacSha256(
            deviceKey,
            "IH-CMD-V1".toByteArray(Charsets.UTF_8),
            byteArrayOf(cmd),
            counterBe,
            challenge,
        )

    fun macEndpointTag(
        deviceKey: ByteArray,
        counterBe: ByteArray,
        challenge: ByteArray,
        portBe: ByteArray,
        hostLen: Byte,
        hostBytes: ByteArray,
    ): ByteArray = hmacSha256(
        deviceKey,
        "IH-MAC-EP-V1".toByteArray(Charsets.UTF_8),
        counterBe,
        challenge,
        portBe,
        byteArrayOf(hostLen),
        hostBytes,
    )

    fun responseTag(
        deviceKey: ByteArray,
        state: Byte,
        errCodeBe: ByteArray,
        challenge: ByteArray,
        msgLen: Byte,
        msgBytes: ByteArray,
    ): ByteArray = hmacSha256(
        deviceKey,
        "IH-RSP-V1".toByteArray(Charsets.UTF_8),
        byteArrayOf(state),
        errCodeBe,
        challenge,
        byteArrayOf(msgLen),
        msgBytes,
    )

    fun eventTag(
        deviceKey: ByteArray,
        state: Byte,
        seqBe: ByteArray,
        msgLen: Byte,
        msgBytes: ByteArray,
    ): ByteArray = hmacSha256(
        deviceKey,
        "IH-EVT-V1".toByteArray(Charsets.UTF_8),
        byteArrayOf(state),
        seqBe,
        byteArrayOf(msgLen),
        msgBytes,
    )

    /** Separate AES-256-GCM key derived from the pairing key for hotspot credentials. */
    fun deriveApCredsKey(deviceKey: ByteArray): ByteArray =
        hkdfSha256(
            ikm = deviceKey,
            salt = "IH-CREDS-SALT-V1".toByteArray(Charsets.UTF_8),
            info = "IH-AP-CREDS-KEY-V1".toByteArray(Charsets.UTF_8),
        )

    /** Separate AES-256-GCM key derived from the pairing key for clipboard sync. */
    fun deriveClipKey(deviceKey: ByteArray): ByteArray =
        hkdfSha256(
            ikm = deviceKey,
            salt = "IH-CLIP-SALT-V1".toByteArray(Charsets.UTF_8),
            info = "IH-CLIP-KEY-V1".toByteArray(Charsets.UTF_8),
        )

    /** Returns (12-byte fresh nonce, ciphertext+16-byte GCM tag). */
    fun encryptAesGcm(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ctAndTag = cipher.doFinal(plaintext)
        return nonce to ctAndTag
    }

    fun decryptAesGcm(key: ByteArray, nonce: ByteArray, ctAndTag: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ctAndTag)
    }

    fun longToBytesBe(v: Long): ByteArray = ByteBuffer.allocate(8).putLong(v).array()
    fun bytesBeToLong(b: ByteArray, offset: Int = 0): Long = ByteBuffer.wrap(b, offset, 8).long
    fun intToBytesBe(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { out ->
                System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
            }
        }
    }
}
