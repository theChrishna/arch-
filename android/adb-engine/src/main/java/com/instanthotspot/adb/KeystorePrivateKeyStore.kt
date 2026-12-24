package com.instanthotspot.adb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts Kadb's RSA private key PEM using an AES-256-GCM key stored in Android Keystore.
 * Zero extra dependencies.
 */
object KeystoreSecretBox {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "instanthotspot_master_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        return ByteArray(iv.size + ct.size).also { out ->
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
        }
    }

    fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_LEN) { "Encrypted blob too short" }
        val iv = blob.copyOfRange(0, IV_LEN)
        val ct = blob.copyOfRange(IV_LEN, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ct)
    }
}

class KeystorePrivateKeyStore(context: Context) : KadbPrivateKeyStore {
    private val keyFile = File(context.noBackupFilesDir, "kadb_identity.enc")
    private val tmpFile = File(context.noBackupFilesDir, "kadb_identity.enc.tmp")

    override fun readPrivateKeyPem(): ByteArray? {
        if (!keyFile.exists()) return null
        return KeystoreSecretBox.decrypt(keyFile.readBytes())
    }

    override fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
        val enc = KeystoreSecretBox.encrypt(privateKeyPem)
        keyFile.parentFile?.mkdirs()
        tmpFile.writeBytes(enc)
        if (!tmpFile.renameTo(keyFile)) {
            keyFile.writeBytes(enc)
            tmpFile.delete()
        }
    }

    override fun clear() {
        keyFile.delete()
        tmpFile.delete()
    }
}
