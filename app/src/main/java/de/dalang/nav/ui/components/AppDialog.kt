package de.dalang.nav.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

/**
 * Dialog im Stil der App (Aufbau wie [UpdateDialog]) für Rückfragen und kleine Einstellungen — statt des
 * Material-`AlertDialog` mit Textknöpfen: gerundete Fläche in `surface`, Titel, [content] (scrollt, wenn es nicht
 * passt), darunter Knöpfe über die volle Breite wie in den Panels (12 dp gerundet, 48 dp hoch): [confirmLabel] gefüllt,
 * [dismissLabel] umrandet darunter.
 *
 * @param onDismiss Zurück-Taste, Tipp daneben und — ohne [onDismissButton] — der zweite Knopf
 */
@Composable
fun AppDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String? = null,
    onDismissButton: () -> Unit = onDismiss,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface).padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = colors.onSurface)
            Spacer(Modifier.height(12.dp))
            // Textfarbe vorgeben: außerhalb einer Material-Surface wäre sie sonst auch im dunklen Design schwarz
            CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                ProvideTextStyle(MaterialTheme.typography.bodyLarge) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), content = content)
                }
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = colors.onSurface, contentColor = colors.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(confirmLabel, fontSize = 16.sp) }
            if (dismissLabel != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onDismissButton,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(dismissLabel, fontSize = 16.sp) }
            }
        }
    }
}
