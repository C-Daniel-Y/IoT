package cl.ti3042.cajafuerte.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Bloque de colores de la aplicación
private val SafeColors = lightColorScheme(
    primary = Color(0xFF17584E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8EFE6),
    onPrimaryContainer = Color(0xFF123D36),
    secondaryContainer = Color(0xFFD9EAE2),
    onSecondaryContainer = Color(0xFF193E36),
    surfaceContainer = Color(0xFFF1F4F0),
    surfaceVariant = Color(0xFFE8EEE9),
    onSurfaceVariant = Color(0xFF465952),
    outline = Color(0xFF71837B),
    outlineVariant = Color(0xFFCDD9D2),
    secondary = Color(0xFF47685D),
    background = Color(0xFFF5F7F5),
    surface = Color.White,
    error = Color(0xFFB3261E)
)

@Composable
// Bloque de aplicación del tema
fun CajaFuerteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SafeColors,
        content = content
    )
}

// Bloque de encabezado de estado
@Composable
internal fun Encabezado(etiqueta: String, titulo: String, icono: ImageVector) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(icono, null, Modifier.padding(12.dp).size(24.dp))
            }
            Column {
                Text(etiqueta, style = MaterialTheme.typography.labelLarge)
                Text(titulo, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// Bloque de tarjetas de contenido
@Composable
internal fun Tarjeta(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content)
    }
}
