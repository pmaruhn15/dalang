package de.dalang.nav.ui.transit

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.transit.DbCredentials
import de.dalang.nav.transit.DbRealtimeProvider
import de.dalang.nav.ui.components.AppDialog
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Einstellungen „ÖPNV-Echtzeit“: Hauptschalter, darunter je Anbieter. MVG und VAG brauchen nichts weiter; die DB
 * braucht Zugangsdaten des Nutzers aus dem DB API Marketplace (verdeckt angezeigt, nur lokal gespeichert) — ohne sie
 * geht keine Anfrage an die DB. „Speichern und prüfen“ stellt eine Testanfrage und zeigt das Ergebnis als Statuszeile.
 * Änderungen wirken ab der nächsten Suche bzw. Auffrischung.
 */
@Composable
fun RealtimeSettingsDialog(settings: SettingsRepository, onDismiss: () -> Unit) {
    var enabled by remember { mutableStateOf(settings.transitRealtimeEnabled) }
    var mvg by remember { mutableStateOf(settings.transitRealtimeMvg) }
    var vag by remember { mutableStateOf(settings.transitRealtimeVag) }
    // Zugangsdaten absichtlich nur mit remember (nie rememberSaveable): sie gehören nicht in den gesicherten
    // Instanz-Zustand. Eine Drehung überstehen sie trotzdem — die Activity wird dabei nicht neu erzeugt (MainActivity).
    var clientId by remember { mutableStateOf(settings.dbClientId) }
    var apiKey by remember { mutableStateOf(settings.dbApiKey) }
    var reveal by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var dbStatus by remember {
        mutableStateOf(if (DbCredentials.of(settings.dbClientId, settings.dbApiKey) == null) "nicht eingerichtet" else "eingerichtet (noch nicht geprüft)")
    }
    val scope = rememberCoroutineScope()
    // Schließen (Knopf, Zurück, Tipp daneben) speichert die eingetippten Zugangsdaten — sie gingen sonst still verloren
    val close = {
        settings.dbClientId = clientId
        settings.dbApiKey = apiKey
        onDismiss()
    }

    // Dialog im App-Stil (scrollt selbst); „Schließen“ ist der einzige Knopf
    AppDialog(title = "ÖPNV-Echtzeit", onDismiss = close, confirmLabel = "Schließen", onConfirm = close) {
            Column {
                ProviderSwitch("Echtzeit-Quellen nutzen", "Ausfälle, Verspätungen und Gleise zusätzlich zum Fahrplan (Transitous). Abgefragt wird nur für angezeigte Verbindungen.", enabled) {
                    enabled = it; settings.transitRealtimeEnabled = it
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                ProviderSwitch("MVG (München)", "U-Bahn, Tram, Bus, S-Bahn im MVV. Quelle: mvg.de (inoffizielle Schnittstelle)", mvg && enabled, enabled) {
                    mvg = it; settings.transitRealtimeMvg = it
                }
                ProviderSwitch("VAG (Nürnberg/Fürth)", "U-Bahn, Tram, Bus. Offene Daten der VAG (CC-BY 4.0); kennt keine Ausfälle", vag && enabled, enabled) {
                    vag = it; settings.transitRealtimeVag = it
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Deutsche Bahn (bundesweit)", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "S-Bahn, Regional- und Fernverkehr: Ausfälle, echte Gleise, Störungstexte. Braucht eigene, kostenlose Zugangsdaten " +
                        "aus dem DB API Marketplace (Baustein „OpenBoards“). Ohne sie fragt die App die DB nie.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                val mask = if (reveal) VisualTransformation.None else PasswordVisualTransformation()
                val keys = KeyboardOptions(keyboardType = KeyboardType.Password)
                OutlinedTextField(clientId, { clientId = it }, label = { Text("Client-ID") }, singleLine = true,
                    visualTransformation = mask, keyboardOptions = keys, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(apiKey, { apiKey = it }, label = { Text("API-Key") }, singleLine = true,
                    visualTransformation = mask, keyboardOptions = keys, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Verbergen" else "Anzeigen") }
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(enabled = !checking, onClick = {
                        settings.dbClientId = clientId
                        settings.dbApiKey = apiKey
                        checking = true
                        dbStatus = "wird geprüft …"
                        scope.launch {
                            dbStatus = DbRealtimeProvider { DbCredentials.of(settings.dbClientId, settings.dbApiKey) }.check(Instant.now())
                            checking = false
                        }
                    }) { Text("Speichern und prüfen") }
                }
                Text("DB-Echtzeit: $dbStatus", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                Text("„Schließen“ speichert die Zugangsdaten (ohne Prüfung).", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
    }
}

@Composable
private fun ProviderSwitch(title: String, subtitle: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
