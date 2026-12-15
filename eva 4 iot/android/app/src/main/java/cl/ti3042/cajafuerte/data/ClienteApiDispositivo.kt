package cl.ti3042.cajafuerte.data

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import cl.ti3042.cajafuerte.security.PasswordHasher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class DeviceStatus(
    val locked: Boolean,
    val hasPin: Boolean,
    val clientsConnected: Int,
    val stateVersion: Long,
    val pinSaltHex: String,
    val pinIterations: Int,
    val numeroAuditoria: Long?,
    val revisionTarjetas: Long,
    val fallosPin: Int? = null
)

data class AuditoriaFisica(
    val numero: Long,
    val revision: Long,
    val eventos: List<EventoFisico>,
    val usuariosConTarjeta: Set<String>,
    val bloqueosPin: List<Long> = emptyList()
)

// Bloque de comunicación con el ESP32
class DeviceApiClient(
    private val conectividad: ConnectivityManager
) {
    private val redesLocales = ConcurrentHashMap.newKeySet<Network>()
    private val rutaEncontrada = MutableStateFlow(false)
    val hayRuta = rutaEncontrada.asStateFlow()

    // Bloque de selección del Wi-Fi de la caja
    fun observarWifi(): () -> Unit {
        val solicitud = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val observador = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val rutaDirecta = linkProperties.routes.any { ruta ->
                    !ruta.hasGateway() && ruta.destination.prefixLength > 0 &&
                        ruta.destination.contains(DIRECCION_ESP32)
                }
                if (rutaDirecta) redesLocales.add(network) else redesLocales.remove(network)
                rutaEncontrada.value = redesLocales.isNotEmpty()
            }

            override fun onLost(network: Network) {
                redesLocales.remove(network)
                rutaEncontrada.value = redesLocales.isNotEmpty()
            }
        }
        conectividad.registerNetworkCallback(solicitud, observador)
        return {
            conectividad.unregisterNetworkCallback(observador)
            redesLocales.clear()
            rutaEncontrada.value = false
        }
    }

    private fun redEsp32(): Network = redesLocales.firstOrNull()
        ?: throw DeviceApiException("Conéctate a CajaFuerte-IoT y elige mantener la conexión sin internet.")

    // Bloque de consulta de estado
    fun getStatus(): DeviceStatus = getStatus(redEsp32())

    private fun getStatus(red: Network): DeviceStatus {
        val json = request(red, "GET", "/api/status")
        return DeviceStatus(
            locked = json.getBoolean("locked"),
            hasPin = json.getBoolean("hasPin"),
            clientsConnected = json.optInt("clients", 0),
            stateVersion = json.optLong("version", 0L),
            pinSaltHex = json.optString("pinSalt", ""),
            pinIterations = json.optInt("pinIterations", DEFAULT_PIN_ITERATIONS),
            numeroAuditoria = json.optLong("auditoria", -1).takeIf { it >= 0 },
            revisionTarjetas = json.optLong("tarjetas"),
            fallosPin = if (json.has("fallosPin")) json.getInt("fallosPin").coerceIn(0, 3) else null
        )
    }

    // Bloque de envío de órdenes
    fun sendCommand(action: String, deviceKeyHex: String, uid: String, pin: CharArray): EventoFisico? {
        try {
            require(action == ACTION_LOCK || action == ACTION_UNLOCK) {
                "La acción solicitada no está permitida."
            }
            require(deviceKeyHex.matches(Regex("[0-9a-fA-F]{64}"))) {
                "Primero empareja la aplicación con el ESP32."
            }

            val red = redEsp32()
            val currentStatus = getStatus(red)
            val pinSecret = if (action == ACTION_UNLOCK) {
                require(currentStatus.hasPin) { "Primero configura un PIN desde el teclado físico." }
                require(pin.size == PIN_LENGTH) { "El PIN debe tener 6 dígitos." }
                val salt = PasswordHasher.hexToBytes(currentStatus.pinSaltHex)
                PasswordHasher.derive(pin, salt, currentStatus.pinIterations)
            } else {
                byteArrayOf()
            }

            try {
                val challenge = request(red, "GET", "/api/challenge")
                val nonce = challenge.getString("nonce")

                val pinProof = if (action == ACTION_UNLOCK) {
                    hmacSha256(pinSecret, "$nonce\n$action")
                } else {
                    ""
                }

                val auditable = currentStatus.numeroAuditoria != null
                val hora = (System.currentTimeMillis() / 1000).toString()
                val mensaje = "$nonce\n$action\n$pinProof" + if (auditable) "\n$uid\n$hora" else ""
                val form = mutableMapOf(
                    "action" to action,
                    "pinProof" to pinProof,
                    "nonce" to nonce,
                    "signature" to firmar(deviceKeyHex, mensaje)
                )
                if (auditable) {
                    form["uid"] = uid
                    form["time"] = hora
                }
                val respuesta = request(
                    red = red,
                    method = "POST",
                    path = "/api/command",
                    form = form
                )
                if (!auditable) {
                    if (!respuesta.optBoolean("accepted")) throw DeviceApiException("El ESP32 no confirmó la orden.")
                    return null
                }
                val datos = validarRecibo(respuesta, nonce, deviceKeyHex)
                if (!datos.has("evento")) throw DeviceApiException("El ESP32 no devolvió un recibo de la orden.")
                val evento = datos.optJSONObject("evento")?.let(EventoFisico::desdeDispositivo)
                if (evento != null && (evento.uid != uid || evento.metodo != "A" || evento.bloqueada != (action == ACTION_LOCK))) {
                    throw DeviceApiException("El recibo no coincide con la orden enviada.")
                }
                return evento
            } finally {
                pinSecret.fill(0)
            }
        } finally {
            pin.fill('\u0000')
        }
    }

    // Bloque de sincronización y registro de tarjetas
    fun leerAuditoria(claveAdmin: String): AuditoriaFisica {
        val json = operacionAuditoria("LIST", "", claveAdmin)
        val eventos = json.getJSONArray("eventos")
        val tarjetas = json.getJSONArray("tarjetas")
        val bloqueos = json.optJSONArray("bloqueosPin")
        return AuditoriaFisica(
            numero = json.getLong("numero"),
            revision = json.getLong("revision"),
            eventos = List(eventos.length()) { EventoFisico.desdeDispositivo(eventos.getJSONObject(it)) },
            usuariosConTarjeta = List(tarjetas.length()) { tarjetas.getString(it) }.toSet(),
            bloqueosPin = bloqueos?.let { fechas -> List(fechas.length()) { fechas.getLong(it) } }.orEmpty()
        )
    }

    fun restablecerIntentos(uid: String, claveAdmin: String) {
        val respuesta = operacionAuditoria("RESET_PIN_ATTEMPTS", uid, claveAdmin)
        if (!respuesta.optBoolean("ok")) throw DeviceApiException("El ESP32 no confirmó el restablecimiento.")
    }

    fun gestionarTarjeta(uid: String, eliminar: Boolean, claveAdmin: String) {
        val datos = operacionAuditoria(if (eliminar) "REMOVE" else "ASSIGN", uid, claveAdmin)
        if (!datos.optBoolean("ok")) throw DeviceApiException("El ESP32 no confirmó el cambio.")
    }

    private fun operacionAuditoria(accion: String, uid: String, clave: String): JSONObject {
        val red = redEsp32()
        val nonce = request(red, "GET", "/api/challenge").getString("nonce")
        val hora = (System.currentTimeMillis() / 1000).toString()
        val respuesta = request(red, "POST", "/api/audit", mapOf(
            "action" to accion,
            "uid" to uid,
            "nonce" to nonce,
            "time" to hora,
            "signature" to firmar(clave, "$nonce\n$accion\n$uid\n$hora")
        ))
        return validarRecibo(respuesta, nonce, clave)
    }

    // Bloque de solicitud HTTP
    private fun request(
        red: Network,
        method: String,
        path: String,
        form: Map<String, String> = emptyMap()
    ): JSONObject {
        val connection = (red.openConnection(URL(BASE_URL + path), Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/json")
        }

        try {
            if (method == "POST") {
                val body = form.entries.joinToString("&") { (name, value) ->
                    "${encode(name)}=${encode(value)}"
                }
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8"
                )
                connection.outputStream.use { output ->
                    output.write(body.toByteArray(Charsets.UTF_8))
                }
            }

            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (statusCode !in 200..299) {
                val message = try {
                    JSONObject(responseText).optString("error", "El ESP32 rechazó la solicitud.")
                } catch (_: Exception) {
                    "No se pudo completar la solicitud (HTTP $statusCode)."
                }
                if (path == "/api/command" && statusCode == 401 &&
                    message in setOf("PIN incorrecto.", "PIN incorrecto. Bloqueo temporal de 30 segundos.")) {
                    throw PinIncorrectoException(message)
                }
                throw DeviceApiException(message)
            }

            return if (responseText.isBlank()) JSONObject() else JSONObject(responseText)
        } catch (error: IOException) {
            throw DeviceApiException("El ESP32 no respondió. Verifica que esté encendido y que el teléfono siga conectado a CajaFuerte-IoT.", error)
        } finally {
            connection.disconnect()
        }
    }

    // Bloque de firma HMAC
    private fun validarRecibo(respuesta: JSONObject, nonce: String, clave: String): JSONObject {
        val datos = respuesta.getString("datos")
        val esperada = firmar(clave, "$nonce\n$datos")
        if (!MessageDigest.isEqual(esperada.toByteArray(), respuesta.getString("firma").toByteArray())) {
            throw DeviceApiException("No se pudo verificar la respuesta del ESP32.")
        }
        return JSONObject(datos)
    }

    private fun firmar(clave: String, mensaje: String): String {
        val bytes = PasswordHasher.hexToBytes(clave)
        return try {
            hmacSha256(bytes, mensaje)
        } finally {
            bytes.fill(0)
        }
    }

    private fun hmacSha256(keyBytes: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return PasswordHasher.bytesToHex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val BASE_URL = "http://192.168.4.1"
        private val DIRECCION_ESP32 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 4, 1))
        const val ACTION_LOCK = "LOCK"
        const val ACTION_UNLOCK = "UNLOCK"
        const val PIN_LENGTH = 6
        private const val DEFAULT_PIN_ITERATIONS = 20_000
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 4_000
    }
}

open class DeviceApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

class PinIncorrectoException(message: String) : DeviceApiException(message)
