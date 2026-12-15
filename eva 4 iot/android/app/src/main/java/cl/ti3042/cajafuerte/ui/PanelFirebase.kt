package cl.ti3042.cajafuerte.ui

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.firebase.FirebaseApp
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.firestore.*
import cl.ti3042.cajafuerte.data.HistorialFisico
import cl.ti3042.cajafuerte.security.DeviceKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.UUID

// Bloque de sesión Firebase
@Composable
fun CajaFuerteApp() {
    val context = LocalContext.current
    if (FirebaseApp.getApps(context).isEmpty()) {
        Text("Falta configurar Firebase en esta instalación.", Modifier.padding(24.dp))
        return
    }
    val auth = remember { FirebaseAuth.getInstance() }
    var uid by remember { mutableStateOf(auth.currentUser?.uid) }
    DisposableEffect(auth) {
        val listener = FirebaseAuth.AuthStateListener { uid = it.currentUser?.uid }
        auth.addAuthStateListener(listener)
        onDispose { auth.removeAuthStateListener(listener) }
    }
    val internet = recordarInternet()
    val sesion = uid
    if (sesion == null) LoginFirebase(auth, internet)
    else key(sesion) { PanelSesion(sesion, auth, internet) }
}

// Bloque de conexión a internet
@Composable
private fun recordarInternet(): Boolean? {
    val contexto = LocalContext.current
    val red = remember(contexto) { contexto.getSystemService(ConnectivityManager::class.java) }
    var disponible by remember(red) { mutableStateOf<Boolean?>(null) }
    DisposableEffect(red) {
        fun actualizar() {
            val activa = red.activeNetwork
            disponible = activa != null &&
                red.getNetworkCapabilities(activa)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
        val observador = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capacidades: NetworkCapabilities) {
                disponible = capacidades.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }

            override fun onLost(network: Network) = actualizar()
        }
        red.registerDefaultNetworkCallback(observador)
        actualizar()
        onDispose { red.unregisterNetworkCallback(observador) }
    }
    return disponible
}

// Bloque de inicio de sesión
@Composable
private fun LoginFirebase(auth: FirebaseAuth, internet: Boolean?) {
    var correo by remember { mutableStateOf("") }
    var clave by remember { mutableStateOf("") }
    var ocupado by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(24.dp),
                verticalArrangement = Arrangement.Center
            ) {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Encabezado("Acceso a la cuenta", "Caja Fuerte IoT", Icons.Outlined.Lock)
                        OutlinedTextField(
                            value = correo,
                            onValueChange = { correo = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Correo electrónico") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                        )
                        CampoClave(clave, Modifier.fillMaxWidth()) { clave = it }
                        if (internet == false) Text("Sin internet. Conéctate para iniciar sesión.")
                        if (error.isNotEmpty()) {
                            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            enabled = !ocupado && internet != false && correo.isNotBlank() && clave.isNotEmpty(),
                            onClick = {
                                ocupado = true
                                error = ""
                                auth.signInWithEmailAndPassword(correo.trim(), clave).addOnCompleteListener {
                                    ocupado = false
                                    clave = ""
                                    if (!it.isSuccessful) {
                                        error = "No se pudo ingresar. Revisa el correo, la contraseña y la conexión."
                                    }
                                }
                            }
                        ) {
                            Text(if (ocupado) "Ingresando…" else "Ingresar")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CampoClave(valor: String, modifier: Modifier = Modifier, cambiar: (String) -> Unit) {
    OutlinedTextField(valor, cambiar, modifier = modifier, label = { Text("Contraseña") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

// Bloque de acceso por rol
@Composable
private fun PanelSesion(uid: String, auth: FirebaseAuth, internet: Boolean?) {
    val db = remember { FirebaseFirestore.getInstance() }
    val contexto = LocalContext.current
    val historial = remember(contexto.applicationContext) { HistorialFisico(contexto.applicationContext) }
    val ciclo = LocalLifecycleOwner.current
    var perfil by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var perfilLocal by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var perfilEnLinea by remember { mutableStateOf(false) }
    var aviso by remember { mutableStateOf("Consultando cuenta…") }
    var seccion by remember { mutableStateOf("Simulación") }
    var sincronizacion by remember { mutableStateOf("") }
    DisposableEffect(uid) {
        val registro = db.collection("cajaUsuarios").document(uid).addSnapshotListener(MetadataChanges.INCLUDE) { doc, fallo ->
            perfilEnLinea = fallo == null && doc?.metadata?.isFromCache == false
            val activo = doc?.takeIf { it.getBoolean("activo") == true && it.getString("rol") in listOf("admin", "usuario") }
            if (doc != null && !doc.metadata.isFromCache) {
                perfil = activo
                perfilLocal = activo
                if (perfil == null || (seccion == "Usuarios" && perfil?.getString("rol") != "admin")) {
                    seccion = "Simulación"
                }
            } else if (fallo?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                perfil = null
                perfilLocal = null
                seccion = "Simulación"
            } else if (doc?.metadata?.isFromCache == true) {
                perfilLocal = activo
            }
            aviso = when {
                fallo != null -> "No se pudo consultar el acceso. Revisa la conexión y las reglas."
                doc?.metadata?.isFromCache == true -> "Esperando conexión con Firebase…"
                else -> "La cuenta necesita un perfil activo asignado por el administrador."
            }
        }
        onDispose { registro.remove() }
    }
    val cuenta = perfil
    val admin = cuenta?.getString("rol") == "admin" && perfilEnLinea && internet != false
    val puedeSincronizar = cuenta != null && internet != false && perfilEnLinea
    LaunchedEffect(uid, puedeSincronizar, ciclo) {
        if (!puedeSincronizar) return@LaunchedEffect
        ciclo.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            historial.cambios.collect {
                var espera = 2_000L
                while (true) {
                    try {
                        val pendientes = withContext(Dispatchers.IO) { historial.pendientes(uid) }
                        if (pendientes.isEmpty()) {
                            sincronizacion = "Sin eventos pendientes en este teléfono"
                            break
                        }
                        sincronizacion = "Sincronizando respaldo…"
                        for (evento in pendientes) historial.publicar(db, uid, evento)
                        espera = 2_000L
                    } catch (fallo: Exception) {
                        if (fallo is CancellationException && fallo !is TimeoutCancellationException) throw fallo
                        sincronizacion = if ((fallo as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                            "Firestore rechazó la sincronización"
                        } else {
                            "Reintentando sincronización"
                        }
                        delay(espera)
                        espera = (espera * 2).coerceAtMost(30_000L)
                    }
                }
            }
        }
    }
    if (cuenta != null && seccion == "ESP32") {
        DashboardScreen(
            db = db,
            historial = historial,
            uid = uid,
            admin = cuenta.getString("rol") == "admin",
            nombre = cuenta.getString("nombre").orEmpty(),
            internet = internet != false,
            nubeDisponible = puedeSincronizar,
            sincronizacion = if (puedeSincronizar) sincronizacion else "Sincronización en pausa hasta recuperar internet y verificar la cuenta.",
            keyStore = remember(contexto) { DeviceKeyStore(contexto) },
            adminKeys = remember(contexto, uid, cuenta.getString("rol")) {
                if (cuenta.getString("rol") == "admin") DeviceKeyStore(contexto, uid) else null
            },
            onBack = { seccion = "Simulación" }
        )
        return
    }
    Scaffold(
        bottomBar = {
            if (cuenta != null) NavigationBar {
                NavigationBarItem(selected = seccion == "Simulación", onClick = { seccion = "Simulación" },
                    icon = { Icon(Icons.Outlined.Tune, null) }, label = { Text("Simulación") })
                if (admin) NavigationBarItem(selected = seccion == "Usuarios", onClick = { seccion = "Usuarios" },
                    icon = { Icon(Icons.Outlined.People, null) }, label = { Text("Usuarios") })
                NavigationBarItem(selected = false, onClick = { seccion = "ESP32" },
                    icon = { Icon(Icons.Outlined.Memory, null) }, label = { Text("Caja física") })
            }
        }
    ) { margen ->
        Column(Modifier.fillMaxSize().padding(margen).imePadding()
            .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (cuenta != null) Text(if (admin) "Administrador" else "Usuario",
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(cuenta?.getString("nombre") ?: auth.currentUser?.email.orEmpty(),
                        style = MaterialTheme.typography.titleLarge)
                }
                TextButton(onClick = { auth.signOut() }) { Text("Cerrar sesión") }
            }
            if (cuenta == null) {
                Text(if (internet == false) "Sin internet. El control requiere una verificación de la cuenta en esta sesión." else aviso)
                if (perfilLocal != null && internet == false) {
                    RespaldoLocal(historial, uid, perfilLocal?.getString("nombre").orEmpty())
                }
            }
            else key(seccion) {
                if (seccion == "Usuarios" && admin) UsuariosFirebase(db)
                else SimulacionFirebase(db, cuenta, puedeSincronizar)
            }
        }
    }
}

// Bloque de simulación compartida
@Composable
private fun SimulacionFirebase(db: FirebaseFirestore, perfil: DocumentSnapshot, enLinea: Boolean) {
    val caja = remember { db.document("cajaSimulacion/demo") }
    val admin = enLinea && perfil.getString("rol") == "admin"
    var bloqueada by remember { mutableStateOf<Boolean?>(null) }
    var aviso by remember { mutableStateOf("") }
    var ocupado by remember { mutableStateOf(false) }
    DisposableEffect(caja, enLinea) {
        if (!enLinea) {
            bloqueada = null
            return@DisposableEffect onDispose { }
        }
        val estado = caja.addSnapshotListener(MetadataChanges.INCLUDE) { doc, error ->
            bloqueada = if (doc == null || doc.metadata.isFromCache) null else doc.getBoolean("bloqueada") ?: true
            if (error != null) aviso = "No se pudo leer el estado."
        }
        onDispose { estado.remove() }
    }
    Encabezado("Caja simulada", when (bloqueada) {
        true -> "Bloqueada"
        false -> "Abierta"
        null -> if (enLinea) "Esperando estado…" else "Sin conexión a Firebase"
    }, when (bloqueada) {
        true -> Icons.Outlined.Lock
        false -> Icons.Outlined.LockOpen
        null -> Icons.Outlined.CloudQueue
    })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((destino, etiqueta) in listOf(false to "Abrir", true to "Bloquear")) {
            Button(modifier = Modifier.weight(1f), enabled = enLinea && bloqueada != null && destino != bloqueada && !ocupado, onClick = {
                ocupado = true
                aviso = ""
                val evento = caja.collection("historial").document()
                db.runTransaction { tx ->
                    val actual = tx.get(caja).getBoolean("bloqueada") ?: true
                    if (actual != destino) {
                        tx.set(caja, mapOf("bloqueada" to destino, "eventoId" to evento.id))
                        tx.set(evento, mapOf(
                            "uid" to perfil.id,
                            "nombre" to perfil.getString("nombre").orEmpty(),
                            "rol" to perfil.getString("rol").orEmpty(),
                            "bloqueada" to destino,
                            "fecha" to FieldValue.serverTimestamp()
                        ))
                    }
                    Unit
                }.addOnCompleteListener {
                    ocupado = false
                    if (!it.isSuccessful) aviso = "No se pudo simular. Revisa la conexión y tu acceso a la caja."
                }
            }) { Text(etiqueta) }
        }
    }
    if (aviso.isNotEmpty()) Text(aviso)
    if (admin) HistorialSimulacion(caja)
}

// Bloque de historial para administradores
@Composable
private fun HistorialSimulacion(caja: DocumentReference) {
    var historial by remember { mutableStateOf(emptyList<DocumentSnapshot>()) }
    var aviso by remember { mutableStateOf("Cargando historial…") }
    DisposableEffect(caja) {
        val eventos = caja.collection("historial").orderBy("fecha", Query.Direction.DESCENDING).limit(50)
            .addSnapshotListener(MetadataChanges.INCLUDE) { snap, error ->
                historial = if (snap?.metadata?.isFromCache == false) snap.documents else emptyList()
                aviso = when {
                    error != null -> "No se pudo leer el historial."
                    snap == null || snap.metadata.isFromCache -> "Esperando conexión para cargar el historial…"
                    historial.isEmpty() -> "Sin acciones registradas."
                    else -> ""
                }
            }
        onDispose { eventos.remove() }
    }
    Text("Historial de simulación", style = MaterialTheme.typography.titleLarge)
    if (aviso.isNotEmpty()) Text(aviso)
    for (fila in historial) {
        val fecha = fila.getTimestamp("fecha")?.toDate()?.let { DateFormat.getDateTimeInstance().format(it) }.orEmpty()
        val accion = if (fila.getBoolean("bloqueada") == true) "Bloqueo" else "Apertura"
        Tarjeta {
            Text(accion, style = MaterialTheme.typography.titleMedium)
            Text(fila.getString("nombre").orEmpty())
            Text(fecha, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// Bloque de alta de cuentas sin cambiar la sesión administradora
private fun crearUsuario(db: FirebaseFirestore, nombre: String, correo: String, clave: String): Task<Unit> {
    val principal = FirebaseApp.getInstance()
    val appAuxiliar = FirebaseApp.initializeApp(principal.applicationContext, principal.options, "alta-${UUID.randomUUID()}")
    val authAuxiliar = FirebaseAuth.getInstance(appAuxiliar)
    return authAuxiliar.createUserWithEmailAndPassword(correo, clave).continueWithTask { alta ->
        if (alta.exception is FirebaseAuthUserCollisionException) {
            authAuxiliar.signInWithEmailAndPassword(correo, clave)
        } else {
            alta
        }
    }.continueWithTask { acceso ->
        val usuario = acceso.result.user ?: error("No se pudo identificar la cuenta.")
        val perfil = db.collection("cajaUsuarios").document(usuario.uid)
        db.runTransaction { tx ->
            check(!tx.get(perfil).exists()) { "La cuenta ya está en la lista de usuarios." }
            tx.set(perfil, mapOf(
                "nombre" to nombre, "correo" to usuario.email.orEmpty(),
                "rol" to "usuario", "activo" to true
            ))
        }
    }.continueWithTask { resultado ->
        authAuxiliar.signOut()
        appAuxiliar.delete()
        resultado.exception?.let { Tasks.forException<Unit>(it) } ?: Tasks.forResult(Unit)
    }
}

// Bloque de administración de usuarios
@Composable
private fun UsuariosFirebase(db: FirebaseFirestore) {
    var usuarios by remember { mutableStateOf(emptyList<DocumentSnapshot>()) }
    var nombre by remember { mutableStateOf("") }
    var correo by remember { mutableStateOf("") }
    var clave by remember { mutableStateOf("") }
    var seleccionado by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var cambiarAcceso by remember { mutableStateOf<DocumentSnapshot?>(null) }
    var ocupado by remember { mutableStateOf(false) }
    var aviso by remember { mutableStateOf("") }
    DisposableEffect(db) {
        val registro = db.collection("cajaUsuarios").orderBy("nombre").addSnapshotListener { snap, fallo ->
            usuarios = snap?.documents.orEmpty()
            if (fallo != null) aviso = "No se pudo cargar la lista de usuarios."
        }
        onDispose { registro.remove() }
    }
    fun limpiar() { seleccionado = null; correo = ""; nombre = ""; clave = "" }
    fun guardar(operacion: () -> Task<*>) {
        ocupado = true
        aviso = ""
        operacion().addOnCompleteListener {
            ocupado = false
            if (it.isSuccessful) { limpiar(); aviso = "Cambio guardado." }
            else aviso = it.exception?.localizedMessage ?: "No se pudo guardar."
        }
    }
    Encabezado("Administración", "Usuarios", Icons.Outlined.People)
    Tarjeta {
        Text(if (seleccionado == null) "Crear usuario" else "Editar usuario", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(nombre, { nombre = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Nombre") })
        if (seleccionado == null) {
            OutlinedTextField(correo, { correo = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Correo") })
            CampoClave(clave, Modifier.fillMaxWidth()) { clave = it }
        } else Text(seleccionado?.getString("correo").orEmpty())
        Button(modifier = Modifier.fillMaxWidth(), enabled = !ocupado && nombre.trim().length in 1..60 && (seleccionado != null || (correo.isNotBlank() && clave.length >= 8)), onClick = {
            val id = seleccionado?.id
            guardar {
                if (id == null) crearUsuario(db, nombre.trim(), correo.trim(), clave)
                else db.collection("cajaUsuarios").document(id).update("nombre", nombre.trim())
            }
        }) { Text(if (seleccionado == null) "Crear cuenta" else "Guardar nombre") }
        if (seleccionado != null) TextButton(enabled = !ocupado, onClick = { limpiar() }) { Text("Cancelar edición") }
        if (aviso.isNotEmpty()) Text(aviso)
    }
    Text("Cuentas registradas", style = MaterialTheme.typography.titleLarge)
    for (usuario in usuarios) {
        Tarjeta {
            Text("${usuario.getString("nombre")} · ${if (usuario.getString("rol") == "admin") "Administrador" else "Usuario"}")
            val activo = usuario.getBoolean("activo") == true
            Text("${usuario.getString("correo").orEmpty()} · ${if (activo) "Activo" else "Inactivo"}")
            if (usuario.getString("rol") == "usuario") Row {
                TextButton(enabled = !ocupado, onClick = { seleccionado = usuario; nombre = usuario.getString("nombre").orEmpty(); clave = "" }) { Text("Editar") }
                TextButton(enabled = !ocupado, onClick = { cambiarAcceso = usuario }) { Text(if (activo) "Desactivar" else "Reactivar") }
            }
        }
    }
    cambiarAcceso?.let { usuario ->
        val activar = usuario.getBoolean("activo") != true
        val accion = if (activar) "Reactivar" else "Desactivar"
        AlertDialog(onDismissRequest = { cambiarAcceso = null }, title = { Text("¿$accion a ${usuario.getString("nombre")}?") },
            text = { Text(if (activar) "El usuario recuperará el acceso a la caja." else "Se quitará el acceso a la caja. El historial se conservará.") },
            confirmButton = { TextButton(onClick = {
                cambiarAcceso = null
                guardar { usuario.reference.update("activo", activar) }
            }) { Text(accion) } },
            dismissButton = { TextButton(onClick = { cambiarAcceso = null }) { Text("Cancelar") } })
    }
}
