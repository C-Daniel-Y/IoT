package cl.ti3042.cajafuerte.security

import android.content.Context
import kotlinx.coroutines.sync.Mutex

// Bloque de intentos locales del PIN de la caja
internal class BloqueoPin(context: Context) {
    private val preferencias = context.applicationContext.getSharedPreferences("intentos_pin_caja", Context.MODE_PRIVATE)

    fun fallos(): Int = preferencias.getInt("fallos", 0).coerceIn(0, MAX_INTENTOS)

    fun registrarFallo(): Int {
        val fallos = (fallos() + 1).coerceAtMost(MAX_INTENTOS)
        guardar(fallos)
        return fallos
    }

    fun reiniciar() = guardar(0)

    private fun guardar(fallos: Int) {
        check(preferencias.edit().putInt("fallos", fallos).commit()) {
            "No se pudo guardar el estado de seguridad del PIN."
        }
    }

    companion object {
        const val MAX_INTENTOS = 3
        val ordenar = Mutex()
    }
}
