package cl.ti3042.cajafuerte.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cl.ti3042.cajafuerte.data.DeviceApiException
import cl.ti3042.cajafuerte.data.CopiaLocal
import cl.ti3042.cajafuerte.data.HistorialFisico
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

// Bloque de historial de la caja
@Composable
internal fun PantallaHistorialFisico(
    db: FirebaseFirestore,
    historial: HistorialFisico,
    uid: String,
    nombre: String,
    admin: Boolean,
    nubeDisponible: Boolean,
    sincronizacion: String,
    firmwareAnterior: Boolean,
    tarjetaHabilitada: Boolean,
    claveConfigurada: Boolean,
    errorAuditoria: String?,
    bloqueosPin: List<Long>,
    configurar: () -> Unit,
    gestionar: () -> Unit,
    modifier: Modifier = Modifier
) {
    var verRespaldo by remember(uid) { mutableStateOf(false) }
    val vistaLocal = verRespaldo || !nubeDisponible
    var eventos by remember(uid, vistaLocal) { mutableStateOf(emptyList<DocumentSnapshot>()) }
    var mensaje by remember(uid, vistaLocal) { mutableStateOf("Cargando historial…") }
    var limite by remember(uid, admin) { mutableStateOf(50L) }
    DisposableEffect(db, uid, vistaLocal, limite) {
        if (vistaLocal) return@DisposableEffect onDispose { }
        val escucha = db.collection(HistorialFisico.COLECCION)
            .orderBy("sincronizado", Query.Direction.DESCENDING)
            .limit(limite).addSnapshotListener(MetadataChanges.INCLUDE) { datos, error ->
                eventos = if (error == null && datos?.metadata?.isFromCache == false) datos.documents else emptyList()
                mensaje = when {
                    error != null -> "No se pudo cargar el historial de Firestore."
                    datos?.metadata?.isFromCache != false -> "Esperando datos de Firestore. Puedes abrir el respaldo local."
                    eventos.isEmpty() -> "Aún no hay eventos sincronizados."
                    else -> ""
                }
            }
        onDispose { escucha.remove() }
    }

    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Encabezado("${if (admin) "Administrador" else "Usuario"} · $nombre", "Historial", Icons.Outlined.History)
        }
        item {
            Tarjeta {
                Text(sincronizacion.ifBlank { "Consultando sincronización…" })
                if (nubeDisponible) TextButton(onClick = { verRespaldo = !verRespaldo }) {
                    Text(if (vistaLocal) "Ver historial compartido" else "Ver respaldo local")
                }
                if (firmwareAnterior) Text("Actualiza el ESP32 para generar nuevos eventos de historial.")
                if (admin) {
                    Text(
                        if (claveConfigurada) "Conéctate a la caja para recuperar sus eventos pendientes."
                        else "Configura la clave de administración para importar eventos y gestionar tarjetas."
                    )
                    errorAuditoria?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (claveConfigurada) {
                        Button(onClick = gestionar, enabled = tarjetaHabilitada, modifier = Modifier.fillMaxWidth()) {
                            Text("Gestionar tarjetas")
                        }
                    }
                    TextButton(onClick = configurar) { Text("Clave de administración") }
                }
            }
        }
        if (admin && bloqueosPin.isNotEmpty()) item {
            Tarjeta {
                Text("Bloqueos por 3 PIN incorrectos · ESP32", style = MaterialTheme.typography.titleMedium)
                val formato = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                bloqueosPin.asReversed().forEach { fecha ->
                    Text(if (fecha > 0) formato.format(Date(fecha * 1000L)) else "Bloqueo sin hora sincronizada")
                }
            }
        }
        if (vistaLocal) item { RespaldoLocal(historial, uid, nombre) }
        if (!vistaLocal && mensaje.isNotEmpty()) item { Text(mensaje) }
        items(eventos, key = { it.id }) { evento ->
            val bloqueada = evento.getBoolean("bloqueada") == true
            val metodo = when (evento.getString("metodo")) {
                "R" -> "Tarjeta RFID" to Icons.Outlined.Contactless
                "K" -> "Teclado físico" to Icons.Outlined.Dialpad
                else -> "App Android" to Icons.Outlined.PhoneAndroid
            }
            Tarjeta {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(metodo.second, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(if (bloqueada) "Cerró" else "Abrió", style = MaterialTheme.typography.titleMedium)
                }
                Text("${evento.getString("nombre").orEmpty()} · ${metodo.first}")
                val formato = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                val fecha = evento.getLong("fecha")?.takeIf { it > 0 }?.let { formato.format(Date(it * 1000)) }
                val subida = evento.getTimestamp("sincronizado")?.toDate()?.let(formato::format)
                Text(
                    fecha ?: (subida?.let { "Hora local sin registrar · Sincronizado $it" } ?: "Hora local sin registrar"),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (eventos.size.toLong() == limite) item {
            OutlinedButton(onClick = { limite += 50 }, modifier = Modifier.fillMaxWidth()) {
                Text("Mostrar más eventos")
            }
        }
    }
}

// Bloque de consulta del respaldo SQLite
@Composable
internal fun RespaldoLocal(historial: HistorialFisico, uid: String, nombre: String) {
    var registros by remember(historial, uid) { mutableStateOf<List<CopiaLocal>?>(null) }
    var mensaje by remember(historial, uid) { mutableStateOf("Leyendo el respaldo…") }
    val cambios by historial.cambios.collectAsState()
    LaunchedEffect(historial, uid, cambios) {
        try {
            val (filas, pendientes) = withContext(Dispatchers.IO) {
                historial.respaldo(uid) to historial.totalPendientes(uid)
            }
            registros = filas
            mensaje = if (filas.isEmpty()) "Todavía no hay movimientos guardados en este teléfono."
                else "Pendientes de subir: $pendientes"
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            registros = null
            mensaje = "No se pudo leer el respaldo de este teléfono."
        }
    }
    Text("Respaldo local · SQLite", style = MaterialTheme.typography.titleMedium)
    Text(mensaje)
    registros.orEmpty().forEach { fila ->
        val evento = fila.evento
        val metodo = when (evento.metodo) {
            "R" -> "Tarjeta RFID"
            "K" -> "Teclado físico"
            else -> "App Android"
        }
        val autor = when (evento.uid) {
            uid -> nombre.ifBlank { "Tu cuenta" }
            "" -> "Sin identificar"
            else -> "Otra cuenta"
        }
        Tarjeta {
            Text(if (evento.bloqueada) "Cerró" else "Abrió", style = MaterialTheme.typography.titleMedium)
            Text("$autor · $metodo")
            if (evento.fecha > 0) Text(
                DateFormat.getDateTimeInstance().format(Date(evento.fecha * 1000)),
                style = MaterialTheme.typography.bodySmall
            )
            Text(if (fila.sincronizada) "Sincronizado" else "Pendiente de sincronizar")
        }
    }
}

// Bloque de asignación de tarjetas por el administrador
@Composable
internal fun GestionTarjetas(
    db: FirebaseFirestore,
    asignadas: Set<String>,
    conectado: Boolean,
    gestionar: suspend (String, Boolean) -> Unit,
    cerrar: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var personas by remember { mutableStateOf(emptyList<DocumentSnapshot>()) }
    var operativo by remember { mutableStateOf(false) }
    var aviso by remember { mutableStateOf("") }
    DisposableEffect(db) {
        val registro = db.collection("cajaUsuarios").orderBy("nombre").addSnapshotListener { datos, error ->
            personas = datos?.documents.orEmpty()
            if (error != null) aviso = "No se pudieron cargar las cuentas."
        }
        onDispose { registro.remove() }
    }

    AlertDialog(
        onDismissRequest = { if (!operativo) cerrar() },
        title = { Text("Tarjetas RFID") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Abre la caja y elige una cuenta. Luego pulsa B en el teclado, ingresa el PIN y acerca la tarjeta.")
                if (aviso.isNotBlank()) Text(aviso, color = MaterialTheme.colorScheme.primary)
                personas.forEach { persona ->
                    val asignada = persona.id in asignadas
                    val activa = persona.getBoolean("activo") == true
                    if (activa || asignada) Tarjeta {
                        val nombre = persona.getString("nombre").orEmpty()
                        Text(nombre, style = MaterialTheme.typography.titleMedium)
                        Text(if (asignada) "Tarjeta asignada" else "Sin tarjeta")
                        TextButton(enabled = conectado && !operativo, onClick = {
                            operativo = true
                            aviso = ""
                            scope.launch {
                                try {
                                    gestionar(persona.id, asignada)
                                    aviso = if (asignada) "Tarjeta retirada de $nombre."
                                        else "Registro preparado para $nombre durante 90 segundos. Confírmalo en el teclado."
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    aviso = (error as? DeviceApiException)?.message
                                        ?: "No se pudo cambiar la tarjeta."
                                } finally {
                                    operativo = false
                                }
                            }
                        }) { Text(if (asignada) "Quitar tarjeta" else "Preparar registro") }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !operativo, onClick = cerrar) { Text("Cerrar") } }
    )
}
