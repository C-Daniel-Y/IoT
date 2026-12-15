package cl.ti3042.cajafuerte

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import cl.ti3042.cajafuerte.ui.CajaFuerteApp
import cl.ti3042.cajafuerte.ui.CajaFuerteTheme

// Bloque de inicio de la aplicación
class MainActivity : ComponentActivity() {
    // Bloque de carga de la pantalla
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            CajaFuerteTheme {
                CajaFuerteApp()
            }
        }

    }
}
