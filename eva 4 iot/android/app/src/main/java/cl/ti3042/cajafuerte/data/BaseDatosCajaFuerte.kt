package cl.ti3042.cajafuerte.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cl.ti3042.cajafuerte.security.PasswordHasher

data class SafeEvent(
    val id: Long,
    val action: String,
    val result: String,
    val timeMillis: Long
)

// Bloque de base de datos local
class SafeDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {
    // Bloque de creación de tablas
    override fun onCreate(db: SQLiteDatabase) {
        // Bloque de tabla de usuarios
        db.execSQL(
            """
            CREATE TABLE accounts (
                username TEXT PRIMARY KEY COLLATE NOCASE,
                password_salt BLOB NOT NULL,
                password_hash BLOB NOT NULL,
                iterations INTEGER NOT NULL
            )
            """.trimIndent()
        )

        // Bloque de tabla de historial
        db.execSQL(
            """
            CREATE TABLE events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                action TEXT NOT NULL,
                result TEXT NOT NULL,
                time_millis INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    // Bloque de actualización de base de datos
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    }

    // Bloque de consulta de cuenta
    fun hasAccount(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM accounts LIMIT 1", null).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    // Bloque de registro de cuenta
    fun createAccount(username: String, password: CharArray) {
        try {
            val cleanName = username.trim()
            require(cleanName.length in 3..32) { "El usuario debe tener entre 3 y 32 caracteres." }
            require(password.size >= 8) { "La contraseña debe tener al menos 8 caracteres." }
            require(!hasAccount()) { "Este teléfono ya tiene una cuenta configurada." }

            val salt = PasswordHasher.newSalt()
            val hash = PasswordHasher.derive(password, salt, PasswordHasher.ACCOUNT_ITERATIONS)
            val values = ContentValues().apply {
                put("username", cleanName)
                put("password_salt", salt)
                put("password_hash", hash)
                put("iterations", PasswordHasher.ACCOUNT_ITERATIONS)
            }

            writableDatabase.insertOrThrow("accounts", null, values)
            addEvent("CONFIGURACIÓN", "Cuenta local creada")
            hash.fill(0)
        } finally {
            password.fill('\u0000')
        }
    }

    // Bloque de validación de acceso
    fun verifyAccount(username: String, password: CharArray): Boolean {
        try {
            readableDatabase.query(
                "accounts",
                arrayOf("password_salt", "password_hash", "iterations"),
                "username = ?",
                arrayOf(username.trim()),
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                if (!cursor.moveToFirst()) return false

                val salt = cursor.getBlob(0)
                val expected = cursor.getBlob(1)
                val iterations = cursor.getInt(2)
                val actual = PasswordHasher.derive(password, salt, iterations)
                val valid = PasswordHasher.matches(expected, actual)
                actual.fill(0)
                return valid
            }
        } finally {
            password.fill('\u0000')
        }
    }

    // Bloque de registro de eventos
    fun addEvent(action: String, result: String) {
        val values = ContentValues().apply {
            put("action", action.take(32))
            put("result", result.take(120))
            put("time_millis", System.currentTimeMillis())
        }
        writableDatabase.insert("events", null, values)

        writableDatabase.execSQL(
            "DELETE FROM events WHERE id NOT IN (SELECT id FROM events ORDER BY id DESC LIMIT 100)"
        )
    }

    // Bloque de consulta del historial
    fun recentEvents(limit: Int = 20): List<SafeEvent> {
        val result = mutableListOf<SafeEvent>()
        readableDatabase.query(
            "events",
            arrayOf("id", "action", "result", "time_millis"),
            null,
            null,
            null,
            null,
            "id DESC",
            limit.coerceIn(1, 100).toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += SafeEvent(
                    id = cursor.getLong(0),
                    action = cursor.getString(1),
                    result = cursor.getString(2),
                    timeMillis = cursor.getLong(3)
                )
            }
        }
        return result
    }

    companion object {
        private const val DATABASE_NAME = "caja_fuerte_local.db"
        private const val DATABASE_VERSION = 1
    }
}
