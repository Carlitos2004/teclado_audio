package cl.utem.asistente.biometrico.senior

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ─────────────────────────────────────────────────────────────────────────────
// PALETA DE COLORES — Alto contraste para adultos mayores
// ─────────────────────────────────────────────────────────────────────────────

private val BgPrimary        = Color(0xFF0D1117)   // negro profundo
private val BgSurface        = Color(0xFF161B22)   // superficies elevadas
private val AccentBlue       = Color(0xFF2196F3)   // azul principal (micrófono)
private val AccentBlueDark   = Color(0xFF1565C0)   // azul oscuro (gradiente)
private val ListeningRed     = Color(0xFFE53935)   // rojo "grabando"
private val ListeningRedDark = Color(0xFFB71C1C)
private val TextPrimary      = Color(0xFFFFFFFF)
private val TextSecondary    = Color(0xFFB0BEC5)
private val TextListening    = Color(0xFF80DEEA)   // cian suave al escuchar
private val BtnSwitch        = Color(0xFF1E3A5F)
private val BtnDelete        = Color(0xFF4E342E)
private val BtnDone          = Color(0xFF1B5E20)

// ─────────────────────────────────────────────────────────────────────────────
// PANTALLA PRINCIPAL DEL TECLADO
// ─────────────────────────────────────────────────────────────────────────────

@Composable
fun SeniorKeyboardScreen(
    isListening: Boolean,
    statusText: String,
    lastTranscript: String,
    onMicClick: () -> Unit,
    onDeleteWord: () -> Unit,
    onConfirm: () -> Unit,
    onSwitchKeyboard: () -> Unit
) {
    // ── Animación de pulso del micrófono (solo cuando está escuchando) ────────
    val infiniteTransition = rememberInfiniteTransition(label = "mic_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1.00f,
        targetValue  = 1.18f,
        animationSpec = infiniteRepeatable(
            animation  = tween(550, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )
    val micButtonScale = if (isListening) pulseScale else 1f

    // ── Halo de brillo animado (solo cuando está escuchando) ──────────────────
    val haloAlpha by infiniteTransition.animateFloat(
        initialValue = 0.08f,
        targetValue  = 0.25f,
        animationSpec = infiniteRepeatable(
            animation  = tween(700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "halo_alpha"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(320.dp) // ← AUMENTAMOS LA ALTURA PARA DAR MÁS ESPACIO
            .background(BgPrimary)
            // ← PADDING INFERIOR DE 48dp PARA SALVAR LA BARRA DE NAVEGACIÓN DE SAMSUNG
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {

        // ── 1. Texto de estado (con Crossfade para transición suave) ──────────
        Crossfade(
            targetState  = statusText,
            animationSpec = tween(durationMillis = 250),
            label = "status_crossfade"
        ) { text ->
            Text(
                text       = text,
                color      = if (isListening) TextListening else TextSecondary,
                fontSize   = 17.sp,
                fontWeight = FontWeight.Medium,
                textAlign  = TextAlign.Center,
                maxLines   = 2,
                modifier   = Modifier.fillMaxWidth()
            )
        }

        // ── 2. Botón de micrófono con halo y pulso ────────────────────────────
        Box(contentAlignment = Alignment.Center) {

            // Halo exterior (solo cuando escucha)
            if (isListening) {
                Box(
                    modifier = Modifier
                        .size(160.dp)
                        .clip(CircleShape)
                        .background(ListeningRed.copy(alpha = haloAlpha))
                )
            }

            // Botón principal
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(96.dp)
                    .scale(micButtonScale)
                    .clip(CircleShape)
                    .background(
                        brush = Brush.radialGradient(
                            colors = if (isListening)
                                listOf(ListeningRed, ListeningRedDark)
                            else
                                listOf(AccentBlue, AccentBlueDark)
                        )
                    )
                    .then(
                        if (isListening)
                            Modifier.border(3.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                        else
                            Modifier
                    )
                    .clickable { onMicClick() }
            ) {
                Icon(
                    imageVector = if (isListening) Icons.Filled.MicOff else Icons.Filled.Mic,
                    contentDescription = if (isListening) "Detener dictado" else "Iniciar dictado",
                    tint   = TextPrimary,
                    modifier = Modifier.size(50.dp)
                )
            }
        }

        // ── 3. Fila de botones de acción ─────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SeniorActionButton(
                icon     = Icons.Filled.Keyboard,
                label    = "Teclado",
                color    = BtnSwitch,
                modifier = Modifier.weight(1f),
                onClick  = onSwitchKeyboard
            )
            SeniorActionButton(
                icon     = Icons.Filled.Backspace,
                label    = "Borrar",
                color    = BtnDelete,
                modifier = Modifier.weight(1f),
                onClick  = onDeleteWord
            )
            SeniorActionButton(
                icon     = Icons.Filled.Check,
                label    = "Listo",
                color    = BtnDone,
                modifier = Modifier.weight(1f),
                onClick  = onConfirm
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// BOTÓN DE ACCIÓN REUTILIZABLE
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun SeniorActionButton(
    icon: ImageVector,
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    iconSize: Dp = 28.dp,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(color)
            .clickable { onClick() }
            .padding(vertical = 12.dp)
    ) {
        Icon(
            imageVector       = icon,
            contentDescription = label,
            tint              = TextPrimary,
            modifier          = Modifier.size(iconSize)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text       = label,
            color      = TextPrimary,
            fontSize   = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}