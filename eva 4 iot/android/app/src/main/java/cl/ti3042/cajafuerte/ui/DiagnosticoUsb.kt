package cl.ti3042.cajafuerte.ui

import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cl.ti3042.cajafuerte.data.DeviceApiException
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Bloque de diagnóstico serial por USB
@Composable
internal fun DiagnosticoUsb() {
    val contexto = LocalContext.current
    val manager = remember(contexto) { contexto.getSystemService(UsbManager::class.java) }
    val scope = rememberCoroutineScope()
    var ocupado by remember { mutableStateOf(false) }
    var respuesta by remember { mutableStateOf("") }
    Tarjeta {
        Text("Diagnóstico USB", style = MaterialTheme.typography.titleMedium)
        Text("Conecta el ESP32 al teléfono con un cable de datos y un adaptador OTG.")
        OutlinedButton(enabled = !ocupado && manager != null, onClick = {
            val usb = manager ?: return@OutlinedButton
            ocupado = true
            respuesta = ""
            scope.launch {
                try {
                    val placa = usb.deviceList.values.firstOrNull {
                        (it.vendorId == 0x1A86 && it.productId == 0x55D4) ||
                            (it.vendorId == 0x10C4 && it.productId == 0xEA60)
                    } ?: throw DeviceApiException("Android no detectó un ESP32 compatible por USB.")
                    if (!usb.hasPermission(placa)) {
                        val permiso = PendingIntent.getBroadcast(
                            contexto, 0, Intent("cl.ti3042.cajafuerte.USB_PERMISSION").setPackage(contexto.packageName),
                            PendingIntent.FLAG_IMMUTABLE
                        )
                        usb.requestPermission(placa, permiso)
                        respuesta = "Autoriza el acceso USB para leer el estado."
                        val limite = SystemClock.elapsedRealtime() + 15_000
                        while (!usb.hasPermission(placa) && SystemClock.elapsedRealtime() < limite) delay(200)
                        if (!usb.hasPermission(placa)) throw DeviceApiException("Permiso USB pendiente o rechazado.")
                    }
                    val puerto = UsbSerialProber.getDefaultProber().probeDevice(placa)?.ports?.firstOrNull()
                        ?: throw DeviceApiException("El puente serial de este ESP32 no es compatible.")
                    respuesta = withContext(Dispatchers.IO) { consultarUsb(usb, puerto) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    respuesta = (error as? DeviceApiException)?.message ?: "Se perdió el enlace USB. Vuelve a conectar el ESP32."
                } finally {
                    ocupado = false
                }
            }
        }) { Text(if (ocupado) "Leyendo…" else "Leer estado por USB") }
        if (respuesta.isNotEmpty()) Text(respuesta)
    }
}

private fun consultarUsb(usb: UsbManager, puerto: UsbSerialPort): String {
    val conexion = usb.openDevice(puerto.device) ?: throw DeviceApiException("No se pudo abrir el puerto USB.")
    try {
        puerto.open(conexion)
        puerto.setParameters(115_200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        val buffer = ByteArray(256)
        val linea = StringBuilder()
        var desbordada = false
        repeat(3) {
            puerto.write("CF:STATUS\n".toByteArray(Charsets.US_ASCII), 500)
            val limite = SystemClock.elapsedRealtime() + 1_200
            while (SystemClock.elapsedRealtime() < limite) {
                val cantidad = puerto.read(buffer, 150)
                for (i in 0 until cantidad) {
                    val letra = buffer[i].toInt().toChar()
                    if (letra == '\n') {
                        val mensaje = linea.toString().trimEnd()
                        if (!desbordada && mensaje.startsWith("CF:")) {
                            val datos = JSONObject(mensaje.removePrefix("CF:"))
                            if (!datos.getBoolean("uno")) return "ESP32 conectado por USB · Arduino Uno sin respuesta"
                            return if (datos.getBoolean("bloqueada")) "USB · Caja bloqueada" else "USB · Caja abierta"
                        }
                        linea.clear()
                        desbordada = false
                    } else if (linea.length < 256 && !desbordada) {
                        linea.append(letra)
                    } else {
                        desbordada = true
                    }
                }
            }
        }
        throw DeviceApiException("El ESP32 no respondió por USB. Revisa el cable y la versión del firmware.")
    } finally {
        try {
            if (puerto.isOpen) puerto.close()
        } finally {
            conexion.close()
        }
    }
}
