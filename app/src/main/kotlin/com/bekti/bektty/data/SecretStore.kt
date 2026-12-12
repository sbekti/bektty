package com.bekti.bektty.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.bekti.bektty.diag.Logger
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores small secrets (passwords and private keys) as files encrypted with an
 * AES-GCM key that never leaves Android Keystore. Each secret's name is bound to
 * its ciphertext as associated data, so files can't be swapped.
 */
class SecretStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "secrets").apply { mkdirs() }
    private val log = Logger("secrets")

    @Synchronized
    fun put(name: String, value: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        val sealed = cipher.iv + cipher.doFinal(value)
        // Written to the disk before it replaces the old file, so losing power can't leave half a secret.
        val file = file(name)
        val output = file.startWrite()
        try {
            output.write(sealed)
            file.finishWrite(output)
        } catch (failure: IOException) {
            file.failWrite(output)
            throw failure
        }
    }

    /**
     * Returns the secret, or null if there is none or it can't be decrypted, as after a damaged file or
     * a lost Keystore key. Callers then treat it as missing and ask for it again. The file stays, so a
     * passing Keystore failure doesn't lose it.
     */
    @Synchronized
    fun get(name: String): ByteArray? {
        val sealed = try {
            file(name).readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (failure: Exception) {
            log.warn("secret $name unreadable", failure)
            null
        }
    }

    @Synchronized
    fun delete(name: String) {
        file(name).delete()
    }

    private fun file(name: String): AtomicFile {
        require(name.matches(SAFE_NAME)) { "Invalid secret name: $name" }
        return AtomicFile(File(directory, name))
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "bektty-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val SAFE_NAME = Regex("[A-Za-z0-9-]+")
    }
}
