package cl.ti3042.cajafuerte.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

// Bloque de herramientas para contraseñas
object PasswordHasher {
    const val ACCOUNT_ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256

    // Bloque de generación de salt
    fun newSalt(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }

    // Bloque de derivación PBKDF2
    fun derive(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val specification = PBEKeySpec(password, salt, iterations, KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(specification)
                .encoded
        } finally {

            specification.clearPassword()
        }
    }

    // Bloque de comparación de hashes
    fun matches(expected: ByteArray, actual: ByteArray): Boolean {
        return MessageDigest.isEqual(expected, actual)
    }

    // Bloque de formato hexadecimal
    fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") {
        "%02x".format(it.toInt() and 0xff)
    }

    // Bloque de lectura hexadecimal
    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "La cadena hexadecimal tiene una longitud incorrecta." }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
