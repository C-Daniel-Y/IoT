package cl.ti3042.cajafuerte.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class EventoFisico(
    val id: String,
    val numero: Long,
    val fecha: Long,
    val bloqueada: Boolean,
    val metodo: String,
    val uid: String
) {
    companion object {
        fun desdeDispositivo(json: JSONObject): EventoFisico = EventoFisico(
            json.getString("id"), json.getLong("numero"), json.getLong("fecha"),
            json.getBoolean("bloqueada"), json.getString("metodo"), json.getString("uid")
        )
    }
}

data class CopiaLocal(val evento: EventoFisico, val sincronizada: Boolean)

// Bloque de eventos pendientes de sincronización
class HistorialFisico(contexto: Context) :
    SQLiteOpenHelper(contexto.applicationContext, "historial_fisico.db", null, 1) {
    val cambios = MutableStateFlow(0L)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pendientes (
                cuenta TEXT NOT NULL, id TEXT NOT NULL, numero INTEGER NOT NULL,
                fecha INTEGER NOT NULL, bloqueada INTEGER NOT NULL, metodo TEXT NOT NULL,
                uid TEXT NOT NULL, subido INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (cuenta, id)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, anterior: Int, nueva: Int) = Unit

    fun guardar(cuenta: String, eventos: List<EventoFisico>) {
        if (eventos.isEmpty()) return
        val db = writableDatabase
        var agregados = 0
        db.beginTransaction()
        try {
            for (evento in eventos) {
                val datos = ContentValues().apply {
                    put("cuenta", cuenta)
                    put("id", evento.id)
                    put("numero", evento.numero)
                    put("fecha", evento.fecha)
                    put("bloqueada", if (evento.bloqueada) 1 else 0)
                    put("metodo", evento.metodo)
                    put("uid", evento.uid)
                }
                if (db.insertWithOnConflict("pendientes", null, datos, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    agregados++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (agregados > 0) cambios.update { it + 1 }
    }

    fun pendientes(cuenta: String): List<EventoFisico> = consultar(cuenta, true).map { it.evento }

    fun respaldo(cuenta: String): List<CopiaLocal> = consultar(cuenta, false)

    private fun consultar(cuenta: String, soloPendientes: Boolean): List<CopiaLocal> = readableDatabase.query(
        "pendientes", arrayOf("id", "numero", "fecha", "bloqueada", "metodo", "uid", "subido"),
        if (soloPendientes) "cuenta = ? AND subido = 0" else "cuenta = ?",
        arrayOf(cuenta), null, null,
        if (soloPendientes) "rowid ASC" else "subido ASC, rowid DESC",
        if (soloPendientes) "32" else "50"
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val evento = EventoFisico(
                    cursor.getString(0), cursor.getLong(1), cursor.getLong(2), cursor.getInt(3) != 0,
                    cursor.getString(4), cursor.getString(5)
                )
                add(CopiaLocal(evento, cursor.getInt(6) != 0))
            }
        }
    }

    fun totalPendientes(cuenta: String): Long = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM pendientes WHERE cuenta = ? AND subido = 0", arrayOf(cuenta)
    ).use { cursor ->
        cursor.moveToFirst()
        cursor.getLong(0)
    }

    // Bloque de publicación sin duplicados
    suspend fun publicar(db: FirebaseFirestore, cuenta: String, evento: EventoFisico) {
        val referencia = db.collection(COLECCION).document(evento.id)
        withTimeout(12_000) {
            db.runTransaction { transaccion ->
                if (transaccion.get(referencia).exists()) return@runTransaction Unit
                val nombre = if (evento.uid.isEmpty()) "Sin identificar" else {
                    transaccion.get(db.collection("cajaUsuarios").document(evento.uid)).getString("nombre")
                        ?: "Cuenta no disponible"
                }
                transaccion.set(referencia, mapOf(
                    "uid" to evento.uid,
                    "nombre" to nombre,
                    "bloqueada" to evento.bloqueada,
                    "metodo" to evento.metodo,
                    "numero" to evento.numero,
                    "fecha" to evento.fecha,
                    "sincronizado" to FieldValue.serverTimestamp()
                ))
                Unit
            }.esperar()
        }
        withContext(Dispatchers.IO) {
            val dbLocal = writableDatabase
            dbLocal.beginTransaction()
            try {
                dbLocal.update("pendientes", ContentValues().apply { put("subido", 1) },
                    "cuenta = ? AND id = ?", arrayOf(cuenta, evento.id))
                dbLocal.execSQL(
                    """
                    DELETE FROM pendientes WHERE cuenta = ? AND subido = 1 AND rowid NOT IN (
                        SELECT rowid FROM pendientes WHERE cuenta = ? AND subido = 1 ORDER BY rowid DESC LIMIT 128
                    )
                    """.trimIndent(), arrayOf(cuenta, cuenta)
                )
                dbLocal.setTransactionSuccessful()
            } finally {
                dbLocal.endTransaction()
            }
            cambios.update { it + 1 }
        }
    }

    companion object {
        const val COLECCION = "cajaHistorialFisico"
    }
}

internal suspend fun <T> Task<T>.esperar(): T = suspendCancellableCoroutine { continuacion ->
    addOnCompleteListener { tarea ->
        if (tarea.isSuccessful) continuacion.resume(tarea.result)
        else continuacion.resumeWithException(tarea.exception ?: IllegalStateException("No se pudo sincronizar."))
    }
}
