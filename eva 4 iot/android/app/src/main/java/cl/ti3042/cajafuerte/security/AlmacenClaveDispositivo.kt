package cl.ti3042.cajafuerte.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Bloque de almacenamiento seguro de la clave
class DeviceKeyStore(context: Context, private val adminUid: String? = null) {
    private val clavePreferencia = if (adminUid == null) KEY_CIPHERTEXT else "encrypted_admin_$adminUid"
    private val preferences = context.getSharedPreferences(
        "caja_fuerte_secure_preferences",
        Context.MODE_PRIVATE
    )

    // Bloque de guardado de clave
    fun saveDeviceKey(keyHex: String) {
        require(keyHex.matches(Regex("[0-9a-fA-F]{64}"))) {
            "La clave del dispositivo debe tener 64 caracteres hexadecimales."
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(keyHex.lowercase().toByteArray(Charsets.UTF_8))

        val combined = cipher.iv + encrypted
        preferences.edit()
            .putString(clavePreferencia, Base64.encodeToString(combined, Base64.NO_WRAP))
            .apply()
    }

    // Bloque de lectura de clave
    fun readDeviceKey(): String? {
        val saved = preferences.getString(clavePreferencia, null) ?: return null
        return try {
            val combined = Base64.decode(saved, Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
            val encrypted = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            preferences.edit().remove(clavePreferencia).apply()
            null
        }
    }

    // Bloque de borrado de clave
    fun clear() {
        preferences.edit().remove(clavePreferencia).apply()
    }

    // Bloque de creación de clave AES
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val specification = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        generator.init(specification)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "caja_fuerte_wifi_pairing_key"
        private const val KEY_CIPHERTEXT = "encrypted_device_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val TAG_LENGTH_BITS = 128
    }
}
