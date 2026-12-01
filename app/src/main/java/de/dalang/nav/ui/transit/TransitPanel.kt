package de.dalang.nav.ui.transit

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.navigation.TravelMode
import de.dalang.nav.transit.TransitController
import de.dalang.nav.transit.TransitPhase
import de.dalang.nav.transit.TransitReplan
import de.dalang.nav.transit.TransitUiState
import de.dalang.nav.ui.components.AppDialog
import de.dalang.nav.ui.components.ModeSwitcher

/**
 * ÖPNV-Panel am unteren Rand (MainActivity, anstelle von NavigationPanel/RouteLoadingPanel): in der Vorschau
 * Modus-Umschalter, Zeitwahl und Verbindungsliste; unterwegs das Begleit-Panel mit Zeitleiste und den Vorschlägen
 * der Neuplanung. Zeigt nichts, solange der ÖPNV-Modus kein Ziel hat.
 *
 * @param onClose ✕ in Vorschau und Begleitung (ViewModel.clearRoute — beendet auch Dienst und Fahrtenschreiber)
 */
@Composable
fun TransitPanel(
    state: TransitUiState,
    controller: TransitController,
    travelMode: TravelMode,
    onSelectMode: (TravelMode) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!state.open) return
    // Liste/Zeitleiste scrollen in sich; darüber bleibt Karte sichtbar. Reicht die Höhe trotzdem nicht (Querformat),
    // scrollt das ganze Panel statt oben aus dem Bild zu wachsen.
    val config = LocalConfiguration.current
    val screenHeight = config.screenHeightDp
    // Querformat: Vorschau und Begleit-Panel als Spalte links wie Routenvorschau und Ladeanzeige (routePanelAlignment) —
    // über die volle Breite deckten sie die Karte fast ganz zu
    val side = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val listMax = (screenHeight * if (side) 0.5f else 0.32f).dp
    // Hochformat: über dem Panel bleibt Platz für den Debug-Knopf, der bei hohem Panel nach oben rückt (MainActivity)
    val maxHeight = (if (side) screenHeight * 0.92f else minOf(screenHeight * 0.92f, screenHeight - 140f)).dp
    val panel = modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState())
    val active = state.active
    if (active == null) {
        // Querformat: nicht das ganze Panel scrollt, sondern nur der Teil über der Aktionszeile (pinActions)
        TransitPanelSurface(if (side) modifier.heightIn(max = maxHeight) else panel, side = side) {
            TransitPreviewContent(
                pinActions = side,
                header = {
                    ModeSwitcher(travelMode, onSelectMode)
                    Spacer(Modifier.height(12.dp))
                },
                destinationName = state.destinationName,
                itineraries = state.itineraries,
                selectedIndex = state.selectedIndex,
                onSelect = controller::select,
                onStart = { controller.start() },
                onCancel = onClose,
                onEarlier = (controller::earlier).takeIf { state.canEarlier },
                onLater = (controller::later).takeIf { state.canLater },
                loading = state.loading,
                error = state.error,
                paging = state.paging,
                time = state.time,
                onTime = controller::setTime,
                showDetail = state.detail,
                onDetail = { open -> if (open) controller.openDetail() else controller.closeDetail() },
                waitingForGps = state.waitingForGps,
                approximateOrigin = state.approximateOrigin,
                realtimeSources = state.realtimeSources,
                realtimeUnavailable = state.realtimeUnavailable,
                listMaxHeight = listMax
            )
        }
        return
    }
    val g = state.guidance ?: return
    // Zeitleiste klappt bei jedem Phasen-/Abschnittswechsel zu: nach dem Ausstieg zählt nur noch der Fußweg. Das gilt
    // auch für einen vorläufigen Ausstieg — er kann beliebig lange vorläufig bleiben (wer am Bahnsteig stehen bleibt),
    // darauf wartet die Oberfläche nicht. Wird er zurückgenommen, bleibt die Zeitleiste zu.
    var details by rememberSaveable(g.phase, g.legIndex) { mutableStateOf(false) }
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    TransitCompanionPanel(
        guidance = g,
        // Rückfrage: ein versehentlicher Tipp (Handy in der Tasche) beendet sonst Ansagen und Benachrichtigung
        onStop = { if (g.phase == TransitPhase.ARRIVED) onClose() else confirmStop = true },
        onShowDetails = { details = !details },
        onReplan = controller::replan,
        modifier = panel,
        walk = state.walk,
        replanButton = state.replan == null,
        side = side,
        cancelledLine = cancelledLeg(active, g)?.lineLabel,
        arrival = state.arrival?.let { arrivalSummary(it, active) },
        top = {
            state.replan?.let { ReplanCard(it, controller, listMax) }
            // ohne Quellenzeile: der Pflicht-Link steht in der Vorschau und im Über-Dialog
            if (details) rememberScrollState().let { scroll -> Column(Modifier.heightIn(max = listMax).verticalScroll(scroll)) { TransitTimeline(active, g, scroll = scroll) } }
        }
    )
    if (confirmStop) AppDialog(
        title = "Begleitung beenden?",
        onDismiss = { confirmStop = false },
        confirmLabel = "Beenden",
        onConfirm = { confirmStop = false; onClose() },
        dismissLabel = "Weiter begleiten"
    ) { Text("Ansagen, Benachrichtigung und Live-Daten für diese Verbindung enden.") }
}

/**
 * Neuplanung: Suche läuft, Vorschläge, Fehler mit „Erneut suchen“, oder übernommen ab dem Ausstieg. Ein Tipp wählt einen
 * Vorschlag; er steht dann kurz allein da („wird übernommen“), ein zweiter Tipp nimmt die Wahl zurück
 * ([TransitController.acceptReplan]).
 */
@Composable
private fun ReplanCard(r: TransitReplan, controller: TransitController, maxHeight: Dp) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val title = when {
                r.pending != null -> "Neue Verbindung ab dem Ausstieg"
                r.accepting != null -> "Wird übernommen – zum Abbrechen tippen"
                r.loading -> "Neue Verbindung wird gesucht …"
                r.options.isNotEmpty() -> "Neue Verbindung – zum Übernehmen tippen"
                else -> r.error ?: "Keine Verbindung gefunden"
            }
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            IconButton(onClick = controller::dismissReplan) {
                Icon(Icons.Filled.Close, contentDescription = "Vorschlag schließen", tint = MaterialTheme.colorScheme.onSurface)
            }
        }
        when {
            r.pending != null -> ConnectionCard(r.pending, selected = true) {}
            r.accepting != null -> r.options.getOrNull(r.accepting)?.let { ConnectionCard(it, selected = true) { controller.acceptReplan(r.accepting) } }
            r.loading -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurface)
            r.options.isNotEmpty() -> Column(
                Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                r.options.forEachIndexed { i, it -> ConnectionCard(it, selected = false) { controller.acceptReplan(i) } }
            }
            else -> OutlinedButton(
                onClick = controller::replan,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) { Text("Erneut suchen") }
        }
    }
}
