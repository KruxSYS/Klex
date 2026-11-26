package com.kruxsys.klex.link

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API keys and session cookies for linked services, encrypted with an AES-256-GCM key that lives in the
 * Android Keystore (it never leaves the device's key store). The ciphertext sits in its own "secrets"
 * prefs file, which backup and device transfer exclude (`res/xml/data_extraction_rules.xml`).
 *
 * ✅ Not androidx.security EncryptedSharedPreferences: that library is deprecated; this is the same idea
 * in a few lines. A value that can't be decrypted (key lost after a restore or a factory reset of the
 * key store) reads as null, which shows the service as not linked.
 *
 * Values are never logged.
 */
class SecretStore(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(name: String): String? {
        val stored = sp.getString(name, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            if (bytes.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "a stored secret couldn't be read (${e.javaClass.simpleName}); treating it as unset")
            null
        }
    }

    fun put(name: String, value: String?) {
        if (value == null) {
            sp.edit { remove(name) }
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        sp.edit { putString(name, Base64.encodeToString(sealed, Base64.NO_WRAP)) }
    }

    fun remove(vararg names: String) = sp.edit { names.forEach { remove(it) } }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        const val PREFS = "secrets"
        private const val LOG_TAG = "KlexSecrets"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "klex_linked_services"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        const val SEERR_API_KEY = "seerrApiKey"
        const val SEERR_SESSION = "seerrSession"
        const val TAUTULLI_API_KEY = "tautulliApiKey"
    }
}
