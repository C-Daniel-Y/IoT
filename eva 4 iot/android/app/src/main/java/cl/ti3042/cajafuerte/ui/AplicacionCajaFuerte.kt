package cl.ti3042.cajafuerte.ui

import android.content.Intent
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cl.ti3042.cajafuerte.data.AuditoriaFisica
import cl.ti3042.cajafuerte.data.DeviceApiClient
import cl.ti3042.cajafuerte.data.DeviceApiException
import cl.ti3042.cajafuerte.data.DeviceStatus
import cl.ti3042.cajafuerte.data.HistorialFisico
import cl.ti3042.cajafuerte.data.PinIncorrectoException
import cl.ti3042.cajafuerte.data.esperar
import cl.ti3042.cajafuerte.security.BloqueoPin
import cl.ti3042.cajafuerte.security.DeviceKeyStore
import cl.ti3042.cajafuerte.data.DeviceApiClient.Companion.ACTION_LOCK
import cl.ti3042.cajafuerte.data.DeviceApiClient.Companion.ACTION_UNLOCK
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
// Bloque de panel principal
internal fun DashboardScreen(
    db: FirebaseFirestore,
    historial: HistorialFisico,
    uid: String,
    admin: Boolean,
    nombre: String,
    internet: Boolean,
    nubeDisponible: Boolean,
    sincronizacion: String,
    keyStore: DeviceKeyStore,
    adminKeys: DeviceKeyStore?,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val context = LocalContext.current
    val ciclo = LocalLifecycleOwner.current
    val bloqueoPin = remember(context) { BloqueoPin(context) }
    val puedeAdministrar = admin && nubeDisponible
    val api = remember(context) { DeviceApiClient(context.getSystemService(ConnectivityManager::class.java)) }
    val hayRuta by api.hayRuta.collectAsState()
    DisposableEffect(api) {
        val dejarDeObservar = api.observarWifi()
        onDispose { dejarDeObservar() }
    }

    var deviceKey by remember { mutableStateOf(keyStore.readDeviceKey().orEmpty()) }
    var claveAdmin by remember(adminKeys) { mutableStateOf(adminKeys?.readDeviceKey().orEmpty()) }
    var status by remember { mutableStateOf<DeviceStatus?>(null) }
    val lecturaActual = status.takeIf { hayRuta }
    var selectedTab by remember { mutableStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showPairingDialog by remember { mutableStateOf(false) }
    var mostrarClaveAdmin by remember { mutableStateOf(false) }
    var mostrarTarjetas by remember { mutableStateOf(false) }
    var auditoria by remember(claveAdmin) { mutableStateOf<AuditoriaFisica?>(null) }
    var errorAuditoria by remember(claveAdmin) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var refreshRequest by remember { mutableStateOf(0) }
    var checking by remember { mutableStateOf(true) }
    var lastReading by remember { mutableStateOf<Long?>(null) }
    var fallosPin by remember { mutableStateOf<Int?>(null) }
    var mostrarRecuperacion by remember { mutableStateOf(false) }
    val intentosActuales = lecturaActual?.fallosPin ?: fallosPin
    val pinBloqueado = intentosActuales == BloqueoPin.MAX_INTENTOS
    LaunchedEffect(pinBloqueado) {
        if (pinBloqueado) pin = "" else mostrarRecuperacion = false
    }

    LaunchedEffect(bloqueoPin) {
        fallosPin = withContext(Dispatchers.IO) { bloqueoPin.fallos() }
    }

    LaunchedEffect(puedeAdministrar) {
        if (!puedeAdministrar) {
            mostrarClaveAdmin = false
            mostrarTarjetas = false
            mostrarRecuperacion = false
        }
    }

    LaunchedEffect(hayRuta, refreshRequest, busy, ciclo, claveAdmin, uid) {
        if (!hayRuta) {
            status = null
            pin = ""
            auditoria = null
            checking = false
            errorMessage = "Conéctate al Wi-Fi de la caja y acepta mantener la red aunque no tenga internet."
            return@LaunchedEffect
        }
        if (busy) return@LaunchedEffect
        ciclo.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            status = null
            pin = ""
            checking = true
            var espera = 2_000L
            while (true) {
                val lectura = try {
                    withContext(Dispatchers.IO) { api.getStatus() }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    errorMessage = (exception as? DeviceApiException)?.message
                        ?: "No se pudo leer el estado del ESP32."
                    null
                }
                status = lectura
                checking = false
                if (lectura != null) {
                    lastReading = System.currentTimeMillis()
                    errorMessage = null
                    espera = 2_000L
                    val numero = lectura.numeroAuditoria
                    if (claveAdmin.isNotEmpty() && numero != null &&
                        (auditoria?.numero != numero || auditoria?.revision != lectura.revisionTarjetas)) {
                        try {
                            auditoria = withContext(Dispatchers.IO) {
                                api.leerAuditoria(claveAdmin).also { lectura ->
                                    historial.guardar(uid, lectura.eventos.filter {
                                        it.metodo != "A" || it.uid.isEmpty() || it.uid == uid
                                    })
                                }
                            }
                            errorAuditoria = null
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            errorAuditoria = (exception as? DeviceApiException)?.message
                                ?: "No se pudo importar el historial de la caja."
                            espera = 8_000L
                        }
                    }
                } else {
                    pin = ""
                    auditoria = null
                    espera = (espera * 2).coerceAtMost(8_000L)
                }
                delay(espera)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Caja física") },
                actions = {
                    TextButton(enabled = !busy, onClick = { showPairingDialog = true }) { Text("Clave API") }
                    TextButton(onClick = onBack) { Text("Volver") }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Outlined.Sensors, null) },
                    label = { Text("Monitoreo") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Outlined.Tune, null) },
                    label = { Text("Activador") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Outlined.History, null) },
                    label = { Text("Historial") }
                )
            }
        }
    ) { padding ->
        if (selectedTab == 0) {
            MonitoringScreen(
                status = lecturaActual,
                errorMessage = errorMessage,
                checking = checking,
                internet = internet,
                lastReading = lastReading,
                onRefresh = { refreshRequest++ },
                onWifiSettings = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                modifier = Modifier.padding(padding)
            )
        } else if (selectedTab == 2) {
            PantallaHistorialFisico(
                db, historial, uid, nombre, puedeAdministrar, nubeDisponible, sincronizacion,
                firmwareAnterior = lecturaActual?.let { it.numeroAuditoria == null } == true,
                tarjetaHabilitada = lecturaActual != null && auditoria != null,
                claveConfigurada = claveAdmin.isNotEmpty(),
                errorAuditoria = errorAuditoria,
                bloqueosPin = auditoria?.bloqueosPin.orEmpty(),
                configurar = { mostrarClaveAdmin = true },
                gestionar = { mostrarTarjetas = true },
                modifier = Modifier.padding(padding)
            )
        } else {
            ControlScreen(
                status = lecturaActual,
                errorMessage = errorMessage,
                checking = checking,
                internet = internet,
                fallosPin = intentosActuales,
                onRecuperar = if (puedeAdministrar && !busy && lecturaActual != null) ({
                    if (lecturaActual.fallosPin != null && claveAdmin.isBlank()) mostrarClaveAdmin = true
                    else mostrarRecuperacion = true
                }) else null,
                hasDeviceKey = deviceKey.isNotBlank(),
                onPair = { showPairingDialog = true },
                pin = pin,
                onPinChange = { newValue ->
                    if (newValue.length <= DeviceApiClient.PIN_LENGTH && newValue.all { it in '0'..'9' }) {
                        pin = newValue
                    }
                },
                busy = busy,
                modifier = Modifier.padding(padding).imePadding(),
                onCommand = enviar@{ action ->
                    if (busy || lecturaActual?.hasPin != true || deviceKey.isBlank() ||
                        (action == ACTION_UNLOCK && (intentosActuales == null || pinBloqueado))) return@enviar
                    val commandKey = deviceKey
                    val commandPin = if (action == ACTION_UNLOCK) pin.toCharArray() else charArrayOf()
                    busy = true
                    pin = ""
                    scope.launch {
                        val result = try {
                            withContext(Dispatchers.IO) {
                                if (!BloqueoPin.ordenar.tryLock()) {
                                    return@withContext "Hay otra orden en curso. Vuelve a consultar el estado."
                                }
                                try {
                                    val apertura = action == ACTION_UNLOCK
                                    if (apertura && lecturaActual.fallosPin == null && bloqueoPin.fallos() >= BloqueoPin.MAX_INTENTOS) {
                                        return@withContext "Desbloqueo bloqueado en este teléfono. Pide ayuda al administrador."
                                    }
                                    val evento = try {
                                        api.sendCommand(action, commandKey, uid, commandPin)
                                    } catch (error: PinIncorrectoException) {
                                        if (lecturaActual.fallosPin != null) return@withContext "PIN incorrecto. Consulta los intentos de la caja."
                                        val restantes = BloqueoPin.MAX_INTENTOS - bloqueoPin.registrarFallo()
                                        return@withContext if (restantes == 0) {
                                            "Tres PIN incorrectos. Desbloqueo bloqueado en este teléfono."
                                        } else {
                                            "${error.message} Intentos restantes: $restantes."
                                        }
                                    }
                                    val guardado = runCatching {
                                        if (evento != null) historial.guardar(uid, listOf(evento))
                                    }.isSuccess
                                    if (apertura && bloqueoPin.fallos() != 0) bloqueoPin.reiniciar()
                                    val mensaje = if (apertura) "Desbloqueo confirmado por el Arduino."
                                        else "Bloqueo confirmado por el Arduino."
                                    if (guardado) mensaje else "$mensaje La app no pudo guardar la copia local."
                                } finally {
                                    BloqueoPin.ordenar.unlock()
                                }
                            }
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            (exception as? DeviceApiException)?.message
                                ?: "No se pudo confirmar la orden."
                        } finally {
                            commandPin.fill('\u0000')
                            fallosPin = bloqueoPin.fallos()
                            status = null
                            checking = true
                            busy = false
                        }
                        snackbars.showSnackbar(result)
                    }
                }
            )
        }
    }

    if (showPairingDialog) {
        PairingDialog(
            currentKey = deviceKey,
            admin = false,
            onDismiss = { showPairingDialog = false },
            onSave = { newKey ->
                try {
                    keyStore.saveDeviceKey(newKey)
                    deviceKey = newKey.lowercase()
                    showPairingDialog = false
                } catch (exception: Exception) {
                    scope.launch {
                        snackbars.showSnackbar(exception.message ?: "La clave no es válida.")
                    }
                }
            },
            onForget = {
                keyStore.clear()
                deviceKey = ""
                showPairingDialog = false
            }
        )
    }
    if (mostrarClaveAdmin && puedeAdministrar && adminKeys != null) {
        PairingDialog(
            currentKey = claveAdmin,
            admin = true,
            onDismiss = { mostrarClaveAdmin = false },
            onSave = { clave ->
                try {
                    adminKeys.saveDeviceKey(clave)
                    claveAdmin = clave.lowercase()
                    mostrarClaveAdmin = false
                } catch (_: Exception) {
                    scope.launch { snackbars.showSnackbar("No se pudo guardar la clave.") }
                }
            },
            onForget = {
                adminKeys.clear()
                claveAdmin = ""
                mostrarClaveAdmin = false
            }
        )
    }
    if (mostrarTarjetas && puedeAdministrar) {
        GestionTarjetas(
            db = db,
            asignadas = auditoria?.usuariosConTarjeta.orEmpty(),
            conectado = lecturaActual?.numeroAuditoria != null && auditoria != null,
            gestionar = { cuenta, eliminar ->
                val clave = claveAdmin
                withContext(Dispatchers.IO) { api.gestionarTarjeta(cuenta, eliminar, clave) }
                auditoria = null
                refreshRequest++
            },
            cerrar = { mostrarTarjetas = false }
        )
    }
    if (mostrarRecuperacion && puedeAdministrar && pinBloqueado && lecturaActual != null) {
        RecuperarPinDialog(
            fisico = lecturaActual.fallosPin != null,
            cancelar = { mostrarRecuperacion = false },
            recuperar = { password ->
                val usuario = FirebaseAuth.getInstance().currentUser?.takeIf { it.uid == uid }
                    ?: throw DeviceApiException("Vuelve a iniciar sesión como administrador.")
                val correo = usuario.email ?: throw DeviceApiException("La cuenta no tiene un correo asociado.")
                withTimeout(12_000L) {
                    usuario.reauthenticate(EmailAuthProvider.getCredential(correo, password)).esperar()
                    val perfil = db.collection("cajaUsuarios").document(uid).get(Source.SERVER).esperar()
                    if (perfil.getBoolean("activo") != true || perfil.getString("rol") != "admin") {
                        throw DeviceApiException("Se necesita un administrador activo.")
                    }
                }
                withContext(Dispatchers.IO) {
                    BloqueoPin.ordenar.withLock {
                        if (lecturaActual.fallosPin != null) api.restablecerIntentos(uid, claveAdmin)
                        if (bloqueoPin.fallos() != 0) bloqueoPin.reiniciar()
                    }
                }
                fallosPin = 0
                mostrarRecuperacion = false
                refreshRequest++
                scope.launch { snackbars.showSnackbar("Intentos restablecidos. El PIN sigue siendo el mismo.") }
            }
        )
    }
}

@Composable
// Bloque de monitoreo
private fun MonitoringScreen(
    status: DeviceStatus?,
    errorMessage: String?,
    checking: Boolean,
    internet: Boolean,
    lastReading: Long?,
    onRefresh: () -> Unit,
    onWifiSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        EstadoCerradura(status, checking)
        Tarjeta {
            Text("Wi-Fi · CajaFuerte-IoT", style = MaterialTheme.typography.titleMedium)
            if (status != null) Text("Caja conectada · ${status.clientsConnected} teléfonos")
            Text(if (internet) "Internet disponible" else "Sin internet · Puedes consultar la caja por su Wi-Fi.")
            lastReading?.let {
                Text("Última respuesta: ${formatTime(it)}", style = MaterialTheme.typography.bodySmall)
            }
            if (status == null) {
                Text(if (checking) "Buscando el ESP32…" else "Sin conexión · Reconexión automática",
                    style = MaterialTheme.typography.titleSmall)
            }
            errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = onWifiSettings, modifier = Modifier.fillMaxWidth()) {
                Text("Abrir ajustes de Wi-Fi")
            }
            TextButton(onClick = onRefresh, enabled = !checking, modifier = Modifier.fillMaxWidth()) {
                Text("Actualizar estado")
            }
        }

        DiagnosticoUsb()
    }
}

// Bloque de estado de la cerradura
@Composable
private fun EstadoCerradura(status: DeviceStatus?, checking: Boolean) {
    val title = when {
        status?.locked == true -> "Bloqueada"
        status != null -> "Abierta"
        checking -> "Consultando…"
        else -> "Sin lectura"
    }
    val icon = when (status?.locked) {
        true -> Icons.Outlined.Lock
        false -> Icons.Outlined.LockOpen
        null -> Icons.Outlined.SensorsOff
    }
    Encabezado("Estado de la cerradura", title, icon)
}

@Composable
// Bloque activador
private fun ControlScreen(
    status: DeviceStatus?,
    errorMessage: String?,
    checking: Boolean,
    internet: Boolean,
    fallosPin: Int?,
    onRecuperar: (() -> Unit)?,
    hasDeviceKey: Boolean,
    onPair: () -> Unit,
    pin: String,
    onPinChange: (String) -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onCommand: (String) -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        EstadoCerradura(status, checking)
        if (!internet && status != null) Text("Sin internet. Los movimientos se guardan en este teléfono.")
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text("Esperando respuesta del Arduino…")
        }
        if (!hasDeviceKey) {
            Text("Agrega la clave API de la caja para enviar órdenes.")
            OutlinedButton(onClick = onPair, modifier = Modifier.fillMaxWidth()) {
                Text("Configurar clave API")
            }
        }

        val canControl = status?.hasPin == true && hasDeviceKey && !busy
        val pinBloqueado = fallosPin == BloqueoPin.MAX_INTENTOS
        val canUnlock = canControl && status.locked && fallosPin != null && !pinBloqueado
        if (pinBloqueado) {
            Text(if (status?.fallosPin != null) "Acceso bloqueado tras 3 PIN incorrectos. Para restablecerlo, el administrador necesita Wi-Fi de la caja e internet."
                else "Apertura bloqueada en este teléfono. Conecta la caja y solicita ayuda al administrador.",
                color = MaterialTheme.colorScheme.error)
            if (onRecuperar != null) TextButton(onClick = onRecuperar) { Text("Restablecer intentos") }
        } else if (fallosPin != null && fallosPin > 0) {
            Text("Intentos restantes: ${BloqueoPin.MAX_INTENTOS - fallosPin}")
        }

        OutlinedTextField(
            value = pin,
            onValueChange = onPinChange,
            label = { Text("PIN de 6 dígitos para desbloquear") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            enabled = canUnlock,
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = { onCommand(ACTION_UNLOCK) },
            enabled = canUnlock && pin.length == DeviceApiClient.PIN_LENGTH,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Desbloquear")
        }

        OutlinedButton(
            onClick = { onCommand(ACTION_LOCK) },
            enabled = canControl && !status.locked,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Bloquear")
        }

        if (status?.hasPin == false) {
            Text("Configura primero un PIN desde el teclado físico del prototipo.")
        }
        errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

// Bloque de recuperación del PIN desde administración
@Composable
private fun RecuperarPinDialog(fisico: Boolean, cancelar: () -> Unit, recuperar: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var clave by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var ocupado by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!ocupado) cancelar() },
        title = { Text("Restablecer intentos") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (fisico) "Confirma tu contraseña de administrador. Se habilitarán los intentos en la caja sin abrirla ni cambiar el PIN."
                    else "Confirma tu contraseña de administrador para habilitar el PIN en este teléfono.")
                OutlinedTextField(
                    value = clave,
                    onValueChange = { clave = it; error = null },
                    enabled = !ocupado,
                    label = { Text("Contraseña de Firebase") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = clave.isNotEmpty() && !ocupado, onClick = {
                val password = clave
                clave = ""
                ocupado = true
                scope.launch {
                    try {
                        recuperar(password)
                    } catch (_: TimeoutCancellationException) {
                        error = "No se pudo verificar la cuenta a tiempo. Revisa la conexión."
                    } catch (error: CancellationException) {
                        throw error
                    } catch (fallo: Exception) {
                        error = (fallo as? DeviceApiException)?.message
                            ?: "No se pudo verificar la contraseña o el acceso del administrador."
                    } finally {
                        ocupado = false
                    }
                }
            }) { Text(if (ocupado) "Verificando…" else "Confirmar") }
        },
        dismissButton = { TextButton(enabled = !ocupado, onClick = cancelar) { Text("Cancelar") } }
    )
}

@Composable
// Bloque de emparejamiento con el ESP32
private fun PairingDialog(
    currentKey: String,
    admin: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onForget: () -> Unit
) {
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (admin) "Clave de administración" else "Clave API del ESP32") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val variable = if (admin) "DEVICE_ADMIN_API_KEY_HEX" else "DEVICE_API_KEY_HEX"
                Text("Copia el valor de $variable desde claves_locales.h.")
                if (currentKey.isNotBlank()) Text("Hay una clave guardada en este teléfono.")
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it.trim()
                        error = null
                    },
                    label = { Text("Clave de 64 caracteres") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (key.matches(Regex("[0-9a-fA-F]{64}"))) onSave(key)
                else error = "La clave debe tener 64 caracteres hexadecimales."
            }) { Text("Guardar clave") }
        },
        dismissButton = {
            Row {
                if (currentKey.isNotBlank()) {
                    TextButton(onClick = onForget) { Text("Olvidar") }
                }
                TextButton(onClick = onDismiss) { Text("Cerrar") }
            }
        }
    )
}

// Bloque de formato de fecha
private fun formatTime(timeMillis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timeMillis))
