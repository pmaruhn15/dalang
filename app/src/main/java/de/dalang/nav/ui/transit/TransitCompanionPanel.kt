package de.dalang.nav.ui.transit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.navigation.formatDistance
import de.dalang.nav.transit.TransitAlight
import de.dalang.nav.transit.TransitArrival
import de.dalang.nav.transit.TransitGuidance
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.transit.TransitLeg
import de.dalang.nav.transit.TransitPhase
import de.dalang.nav.transit.TransitReplanReason
import de.dalang.nav.transit.WalkGuide
import de.dalang.nav.transit.localTime
import de.dalang.nav.ui.theme.DaLangTheme
import java.time.Instant

/** Texte des Begleit-Panels: Hauptzeile, Countdown, Countdown-Beschriftung. */
internal data class CompanionTexts(val action: String, val countdown: String?, val countdownLabel: String?)

/**
 * Rest des Fußwegs für die Anzeige: mit Fußroute der Führung ([walk]) deren Rest — dieselbe Strecke wie Linie und
 * Abbiegezeile. Der Wert der Begleitlogik misst entlang des Fußwegs der Auskunft (abseits davon Luftlinie) und
 * passt deshalb nicht zur gezeichneten Fußroute.
 */
internal fun walkRemainingM(g: TransitGuidance, walk: WalkGuide?): Double? = walk?.remainingM ?: g.distanceToStopM

/** „200 m“ bzw. auf der Luftlinie „200 m Luftlinie“: die Zahl ist dann nicht der Weg, und sie springt beim Wechsel. */
internal fun walkRemainingText(g: TransitGuidance, walk: WalkGuide?): String? =
    walkRemainingM(g, walk)?.formatDistance()?.let { if (walk?.beeline == true) "$it Luftlinie" else it }

/**
 * Zeile unter der Hauptzeile auf einem Fußweg: das nächste Abbiegen der Fußroute, oder der Hinweis, dass es gerade keine
 * gibt und die Karte nur die Richtung zeigt ([WalkGuide.beeline]).
 */
internal fun walkHint(g: TransitGuidance, walk: WalkGuide?): String? = when {
    walk == null -> null
    walk.beeline -> if (g.phase == TransitPhase.WALK_TO_DESTINATION) "Luftlinie zum Ziel – kein Weg in Gehrichtung bekannt"
        else "Luftlinie zur Haltestelle – kein Weg in Gehrichtung bekannt"
    walk.instruction != null -> "In ${walk.distanceToNextM.formatDistance()}: ${walk.instruction}"
    else -> null
}

internal fun companionTexts(g: TransitGuidance, walk: WalkGuide? = null): CompanionTexts {
    val t = g.transitLeg
    val dep = g.secondsToDeparture?.let(::countdownLabel)
    return when (g.phase) {
        TransitPhase.WALK_TO_STOP -> CompanionTexts("Zur Haltestelle ${t?.from?.name ?: ""}", dep, "bis Abfahrt")
        TransitPhase.WAIT -> CompanionTexts("Warten auf ${t?.lineLabel ?: ""}", dep, "bis Abfahrt")
        TransitPhase.TRANSFER -> CompanionTexts("Umsteigen in ${t?.mode?.accusative ?: "die"} ${t?.lineLabel ?: ""}", dep, "bis Abfahrt")
        TransitPhase.RIDE -> CompanionTexts(
            if (g.nextStop == t?.to) "Aussteigen: ${t?.to?.name}" else "Nächster Halt: ${g.nextStop?.name ?: ""}",
            g.secondsToAlight?.let(::countdownLabel), "bis Ausstieg")
        TransitPhase.WALK_TO_DESTINATION -> CompanionTexts("Zu Fuß zum Ziel", walkRemainingM(g, walk)?.formatDistance(), "Luftlinie".takeIf { walk?.beeline == true })
        TransitPhase.ARRIVED -> CompanionTexts("Ziel erreicht", null, null)
    }
}

/**
 * Zusammenfassung am Ziel, zwei Zeilen: „Angekommen 10:42 · 23 min unterwegs“ und
 * „3 min früher als geplant · Tram 1“ bzw. „… · Tram 1 › Bus 2 · 1 Umstieg“. „Unterwegs“ zählt ab dem Start der Begleitung
 * ([TransitArrival.startedAt]), der Vergleich gilt der Ankunft der beim Start gewählten Verbindung.
 */
internal fun arrivalSummary(a: TransitArrival, itinerary: TransitItinerary): Pair<String, String> {
    val min = Math.round((a.at.epochSecond - a.startedAt.epochSecond) / 60.0)
    val duration = if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    val diff = Math.round((a.at.epochSecond - a.plannedArrival.epochSecond) / 60.0)
    val rides = itinerary.transitLegs
    return "${if (a.byGps) "Angekommen" else "Ankunft laut Fahrplan"} ${a.at.localTime(itinerary.legs.last().to.zone)} · $duration unterwegs" to listOfNotNull(
        when {
            !a.byGps -> "ohne GPS geschätzt"
            diff < 0 -> "${-diff} min früher als geplant"
            diff > 0 -> "$diff min später als geplant"
            else -> "wie geplant"
        },
        rides.joinToString(" › ") { it.lineLabel }.takeIf { it.isNotEmpty() },
        when (rides.size) { 0, 1 -> null; 2 -> "1 Umstieg"; else -> "${rides.size - 1} Umstiege" }
    ).joinToString(" · ")
}

/**
 * Warnzeile des Begleit-Panels je Grund der Neuplanung. [cancelledLine] = Linie der ausfallenden Fahrt — das muss nicht
 * die nächste sein ([TransitGuidance.transitLeg]): während der Fahrt kann der Anschluss dahinter ausfallen.
 */
/**
 * Die Fahrt, deren Ausfall die Begleitung meldet (vgl. `cancelIdx` in [de.dalang.nav.transit.TransitProgress]): die erste
 * ausfallende ab dem aktuellen Abschnitt. Die laufende Fahrt zählt nur, wenn ihr Ausstieg entfällt — wer schon drin sitzt
 * und aussteigen kann, den betrifft ein Ausfall dahinter.
 */
internal fun cancelledLeg(itinerary: TransitItinerary, g: TransitGuidance): TransitLeg? =
    itinerary.legs.withIndex().firstOrNull { (i, l) ->
        i >= g.legIndex && l.isTransit && l.isCancelled &&
            !(g.phase == TransitPhase.RIDE && i == g.legIndex && !l.to.cancelled && !l.to.alightingNotAllowed)
    }?.value

internal fun companionWarning(g: TransitGuidance, cancelledLine: String? = null): String? = when (g.replanReason) {
    TransitReplanReason.MISSED -> if (g.phase == TransitPhase.TRANSFER) "Anschluss verpasst" else "${g.transitLeg?.lineLabel ?: "Fahrt"} verpasst"
    TransitReplanReason.CANCELLED -> "${cancelledLine ?: g.transitLeg?.lineLabel ?: "Fahrt"} fällt aus"
    // noch im Fahrzeug bzw. schon ausgestiegen und zu Fuß (die Begleitlogik hält den Grund bis zur neuen Verbindung)
    TransitReplanReason.WRONG_TRIP -> if (g.phase == TransitPhase.RIDE) "Falsche Fahrt? Neue Verbindung ab hier" else "Falsch gefahren – neue Verbindung ab hier"
    TransitReplanReason.MISSED_ALIGHT -> if (g.phase == TransitPhase.RIDE) "Ausstieg verpasst – neue Verbindung ab hier" else "Zu weit gefahren – neue Verbindung ab hier"
    // vorläufig: noch wird nichts gesucht
    TransitReplanReason.LEFT_EARLY -> if (g.alight == TransitAlight.PROVISIONAL) "Unterwegs ausgestiegen?" else "Unterwegs ausgestiegen – neue Verbindung ab hier"
    null -> if (g.connectionAtRisk) "Anschluss gefährdet" else null
}

/**
 * Begleit-Panel für unterwegs: nächste Aktion groß, Restzeit, Linie/Gleis/Verspätung, nächster Halt,
 * Warnung mit „Neue Verbindung“ bei gefährdetem/verpasstem Anschluss oder Ausfall.
 */
@Composable
fun TransitCompanionPanel(
    guidance: TransitGuidance,
    onStop: () -> Unit,
    onShowDetails: () -> Unit,
    onReplan: () -> Unit,
    modifier: Modifier = Modifier,
    now: Instant = Instant.now(),
    /** Abbiege-Führung auf dem Fußweg (Fußroute), wenn es eine gibt. */
    walk: WalkGuide? = null,
    /** false: Neuplanung läuft oder wird schon vorgeschlagen ([top]) — kein zweiter Knopf. */
    replanButton: Boolean = true,
    /** Über dem Panel-Inhalt: Zeitleiste, Vorschläge der Neuplanung. */
    top: (@Composable ColumnScope.() -> Unit)? = null,
    /** Querformat: schmale Spalte links statt über die ganze Breite ([TransitPanelSurface]). */
    side: Boolean = false,
    /** Linie der ausfallenden Fahrt für die Warnzeile ([companionWarning]). */
    cancelledLine: String? = null,
    /** Am Ziel: die zwei Zeilen von [arrivalSummary]. */
    arrival: Pair<String, String>? = null
) {
    val g = guidance
    val texts = companionTexts(g, walk)
    val t = g.transitLeg
    TransitPanelSurface(modifier, side = side) {
        top?.invoke(this)
        val warning = companionWarning(g, cancelledLine)
        if (warning != null) {
            val bg = if (g.replanSuggested) LateColor else WarnColor
            Row(
                Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(12.dp)).background(bg)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(warning, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
                if (replanButton) Button(
                    onClick = onReplan,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = bg),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Neue Verbindung", fontWeight = FontWeight.Bold) }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(texts.action, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2, modifier = Modifier.weight(1f))
            if (texts.countdown != null) Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 12.dp)) {
                Text(texts.countdown, fontSize = 32.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                texts.countdownLabel?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }

        if (g.phase == TransitPhase.ARRIVED && arrival != null) {
            Text(arrival.first, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 4.dp))
            Text(arrival.second, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }

        walkHint(g, walk)?.let {
            Text(it, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 2,
                modifier = Modifier.padding(top = 4.dp))
        }

        if (t != null && g.phase != TransitPhase.ARRIVED && g.phase != TransitPhase.WALK_TO_DESTINATION) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LineBadge(t, fontSize = 16.sp)
                val info = listOfNotNull(
                    t.line?.headsign?.let { "Richtung $it" },
                    if (g.phase == TransitPhase.RIDE) null else t.departurePlatform?.let { "Gleis $it" },
                ).joinToString(" · ")
                Text(info, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, modifier = Modifier.weight(1f))
                DelayLabel(g.delaySec, t.isLive, t.isCancelled, fontSize = 16.sp)
            }
            // Fortschritt auf der Linie: Halte als Punkte, passierte abgeblendet, der nächste mit Ring
            if (g.phase == TransitPhase.RIDE) RideProgressStrip(
                stopStates(g.currentLeg, g.legIndex, g), hexColor(lineColorHex(g.currentLeg)), Modifier.padding(top = 8.dp))
            val sub = when (g.phase) {
                TransitPhase.RIDE -> "noch ${g.remainingStops} ${if (g.remainingStops == 1) "Halt" else "Halte"} · " +
                    "an ${now.plusSeconds(g.secondsToAlight ?: 0L).localTime(t.to.zone)} ${t.to.name}"
                TransitPhase.WALK_TO_STOP -> listOfNotNull(walkRemainingText(g, walk), "ab ${t.startTime.localTime(t.from.zone)}").joinToString(" · ")
                else -> "ab ${t.from.name} ${t.startTime.localTime(t.from.zone)}"
            }
            Text(sub, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(top = 4.dp))
            if (g.phase == TransitPhase.RIDE && g.nextTransfer != null)
                Text("Danach: ${g.nextTransfer.lineLabel} ab ${g.nextTransfer.startTime.localTime(g.nextTransfer.from.zone)}",
                    fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                if (g.phase != TransitPhase.ARRIVED) {
                    Text("Ankunft ${now.plusSeconds(g.secondsToArrival).localTime()}", fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                }
                if (g.estimating && g.phase == TransitPhase.RIDE)
                    Text("geschätzt nach Fahrplan (kein GPS)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            PanelIconButton(onShowDetails, "Verbindung anzeigen") { Icon(Icons.AutoMirrored.Filled.List, null, Modifier.size(28.dp)) }
            PanelIconButton(onStop, "Begleitung beenden") { Icon(Icons.Filled.Close, null, Modifier.size(28.dp)) }
        }
    }
}

@Composable
private fun PanelIconButton(onClick: () -> Unit, label: String, icon: @Composable () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.size(56.dp).semantics { contentDescription = label }
    ) { icon() }
}

@Preview(showBackground = true, widthDp = 380)
@Composable
private fun CompanionWalkPreview() {
    DaLangTheme(darkThemeOverride = false) { TransitCompanionPanel(TransitSamples.guidanceWalking(), {}, {}, {}) }
}

@Preview(showBackground = true, widthDp = 380)
@Composable
private fun CompanionRideDarkPreview() {
    DaLangTheme(darkThemeOverride = true) { TransitCompanionPanel(TransitSamples.guidanceRiding(), {}, {}, {}) }
}

@Preview(showBackground = true, widthDp = 380)
@Composable
private fun CompanionRiskPreview() {
    DaLangTheme(darkThemeOverride = false) {
        TransitCompanionPanel(TransitSamples.guidanceRiding().copy(connectionAtRisk = true), {}, {}, {})
    }
}
