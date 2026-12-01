package de.dalang.nav.ui.transit

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.navigation.formatDistance
import de.dalang.nav.transit.TransitGuidance
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.transit.TransitLeg
import de.dalang.nav.transit.TransitPhase
import de.dalang.nav.transit.TransitStop
import de.dalang.nav.transit.localTime
import de.dalang.nav.ui.theme.DaLangTheme
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt

/** Stand eines Halts in der Begleitung: passiert, der nächste, oder noch voraus. */
internal enum class StopState { PASSED, NEXT, AHEAD }

/**
 * Stand aller Halte ([TransitLeg.allStops]: Einstieg, Zwischenhalte, Ausstieg) der Fahrt [leg] an Stelle [legIndex] der
 * Verbindung — für die Fortschrittsanzeige in Zeitleiste, Begleit-Panel und Karte. Ohne
 * Begleitung (Vorschau) und vor dem Einstieg liegt alles voraus; beim Fahren ist [TransitGuidance.nextStopIndex] der
 * nächste Halt, die davor sind passiert; gefahrene Fahrten (und alles am Ziel) sind passiert.
 */
internal fun stopStates(leg: TransitLeg, legIndex: Int, g: TransitGuidance?): List<StopState> {
    val n = leg.allStops.size
    val next = when {
        g == null || legIndex > g.legIndex -> -1
        legIndex < g.legIndex || g.phase == TransitPhase.ARRIVED -> n
        else -> g.nextStopIndex ?: -1
    }
    return List(n) { i -> if (next < 0 || i > next) StopState.AHEAD else if (i == next) StopState.NEXT else StopState.PASSED }
}

/** Passierte Strecke und Halte: Linienfarbe zur Fläche hin abgeblendet (deckend — halbtransparent addierten sich Linie und Punkt). */
internal fun dimmed(color: Color, surface: Color): Color = lerp(color, surface, 0.65f)

/** Zeile unter der Linie: unterwegs „Noch 3 Halte · 6 min“ bis zum Ausstieg ([riding]), sonst „4 Zwischenhalte · 10 min“. */
internal fun rideSummary(leg: TransitLeg, riding: TransitGuidance?): String {
    if (riding != null) {
        val n = riding.remainingStops
        return listOfNotNull("Noch $n ${if (n == 1) "Halt" else "Halte"}", riding.secondsToAlight?.let(::countdownLabel)).joinToString(" · ")
    }
    val minutes = Math.round((leg.endTime.epochSecond - leg.startTime.epochSecond) / 60.0)
    val stops = when (val n = leg.intermediateStops.size) { 0 -> "ohne Halt"; 1 -> "1 Zwischenhalt"; else -> "$n Zwischenhalte" }
    return "$stops · $minutes min"
}

/**
 * „in 3 min“ bzw. „jetzt“ am nächsten Halt [stop]: am Ausstieg ([alight]) die Schätzung der Begleitung — dieselbe Zahl
 * wie der Countdown im Panel —, sonst die Zeit des Halts gegen [now]. null ohne Zeit, oder wenn sie schon länger vorbei
 * ist (ohne Echtzeit läuft der Fahrplan einer verspäteten Fahrt voraus).
 */
internal fun nextStopEta(stop: TransitStop, alight: Boolean, g: TransitGuidance, now: Instant): String? {
    val s = (if (alight) g.secondsToAlight else (stop.arrival ?: stop.time)?.let { it.epochSecond - now.epochSecond }) ?: return null
    return when {
        s < -60 -> null
        s < 60 -> "jetzt"
        else -> "in ${countdownLabel(s)}"
    }
}

/** Hinweis am Ausstieg der Fahrt an Stelle [legIndex], wenn er der nächste Halt ist (durchgebunden: der Zug fährt als nächste Linie weiter). */
internal fun alightHint(legs: List<TransitLeg>, legIndex: Int): String = when {
    legs.getOrNull(legIndex + 1)?.let { it.isTransit && it.interlineWithPreviousLeg } == true -> "Sitzen bleiben"
    legs.drop(legIndex + 1).any { it.isTransit } -> "Umsteigen"
    else -> "Hier aussteigen"
}

/** Kopfzeile einer Fahrt (Linie, Richtung) als Ziel in [followRows]. */
internal const val FOLLOW_HEAD = -1

/**
 * Zeilen einer Fahrt fürs Mitscrollen, als Index in [TransitLeg.allStops]: `second` wird in den Blick geholt, `first`
 * bleibt darüber sichtbar. Beim Fahren sind das der nächste und der zuletzt passierte Halt; sind die Zwischenhalte
 * zugeklappt ([expanded] = false), gibt es deren Zeilen nicht — dann der Einstieg und die Kopfzeile ([FOLLOW_HEAD]).
 * Vor dem Einstieg ([waiting]) der Einstiegshalt. null: die Fahrt ist nicht dran.
 */
internal fun followRows(states: List<StopState>, waiting: Boolean, expanded: Boolean): Pair<Int, Int>? {
    val next = states.indexOf(StopState.NEXT)
    return when {
        next > 0 -> (if (expanded) next - 1 else 0) to (if (expanded || next == states.lastIndex) next else FOLLOW_HEAD)
        waiting -> 0 to 0
        else -> null
    }
}

/**
 * Scroll-Stellung, die die Zeile bei [top] (px ab Beginn der Zeitleiste) in den Blick holt: [above] px darüber bleiben
 * sichtbar (der zuletzt passierte Halt), höchstens aber ein Drittel der sichtbaren Höhe [viewport] — die Zeile steht so
 * immer im oberen Drittel. [max]: größte mögliche Scroll-Stellung.
 */
internal fun followScrollTarget(top: Int, above: Int, viewport: Int, max: Int): Int =
    (top - above.coerceIn(0, (viewport / 3).coerceAtLeast(0))).coerceIn(0, max.coerceAtLeast(0))

// Maße der Leiste. Jede Zeile zeichnet ihr Stück mit [drawRail] aus genau diesen Werten: eine Achse (Mitte der
// Leistenspalte), eine Breite je Machart — so entsteht über alle Zeilen hinweg eine durchgehende Linie.
/** Spalte der Leiste; Platz für den Ring des nächsten Halts. */
private val RailColumn = 28.dp
/** Linie einer Fahrt. */
private val RailWidth = 6.dp
/** Fußweg: Punkte dieses Durchmessers im Abstand [WalkPitch] (Mitte zu Mitte). */
private val WalkDot = 4.dp
private val WalkPitch = 8.dp
/** Radius der Punkte an Ein- und Ausstieg, Start und Ziel bzw. an Zwischenhalten; der Kern in Flächenfarbe hat den halben Radius. */
private val MajorDot = 8.dp
private val MinorDot = 5.dp
/** Nächster Halt: gefüllter Punkt mit Ring bis [NextRing]. */
private val NextDot = 8.dp
private val NextRing = 11.dp
/** Mindesthöhe des Inhalts einer Zeile: Ein-/Ausstieg, Start, Ziel und nächster Halt bzw. Zwischenhalt. */
private val MajorRow = 44.dp
private val MinorRow = 28.dp
/** Hinterlegung der Zeile, die gerade dran ist. */
private val BandInset = 2.dp
private val BandCorner = 10.dp
/** Abstand des Inhalts zum rechten Rand (die Hinterlegung reicht bis an den Rand). */
private val RowEndPad = 8.dp

/** Stück der Leiste ober- oder unterhalb eines Punkts: Linie einer Fahrt, oder gepunktet für einen Fußweg ([walk]). */
private data class Rail(val color: Color, val walk: Boolean = false)

private enum class Dot { MAJOR, MINOR, NEXT }

/**
 * Leiste einer Zeile über deren volle Höhe: [above] von der Oberkante bis zur Zeilenmitte, [below] von dort bis zur
 * Unterkante, darauf der Punkt [dot] in [dotColor]. Ohne Punkt läuft [above] in einem Stück durch. Farben deckend:
 * Stücke benachbarter Zeilen stoßen so ohne sichtbare Naht aneinander, und der Punkt verdeckt die Stoßstelle in der
 * Zeilenmitte (runde Enden der Linie sind die Punkte an Ein- und Ausstieg).
 */
private fun DrawScope.drawRail(above: Rail?, below: Rail?, dot: Dot?, dotColor: Color, surface: Color, ring: Color) {
    val x = RailColumn.toPx() / 2
    val mid = size.height / 2
    val dotRadius = when (dot) { null -> 0f; Dot.NEXT -> NextRing.toPx(); Dot.MAJOR -> MajorDot.toPx(); Dot.MINOR -> MinorDot.toPx() }
    fun piece(rail: Rail?, y0: Float, y1: Float) {
        if (rail == null) return
        if (!rail.walk) {
            drawLine(rail.color, Offset(x, y0), Offset(x, y1), strokeWidth = RailWidth.toPx())
            return
        }
        // gleichmäßig verteilt mit halbem Abstand zu beiden Enden: so setzt sich die Punktreihe in der Nachbarzeile fort
        val n = ((y1 - y0) / WalkPitch.toPx()).roundToInt().coerceAtLeast(1)
        val step = (y1 - y0) / n
        val r = WalkDot.toPx() / 2
        // um einen Halte-Punkt bleibt frei, sonst ragten angeschnittene Punkte unter ihm hervor
        val clear = dotRadius + r + 1.dp.toPx()
        repeat(n) { k ->
            val y = y0 + (k + 0.5f) * step
            if (dot == null || abs(y - mid) >= clear) drawCircle(rail.color, r, Offset(x, y))
        }
    }
    if (dot == null) piece(above, 0f, size.height) else { piece(above, 0f, mid); piece(below, mid, size.height) }
    val c = Offset(x, mid)
    when (dot) {
        null -> Unit
        Dot.NEXT -> { drawCircle(ring, NextRing.toPx(), c); drawCircle(dotColor, NextDot.toPx(), c) }
        Dot.MAJOR, Dot.MINOR -> { drawCircle(dotColor, dotRadius, c); drawCircle(surface, dotRadius / 2, c) }
    }
}

/**
 * Lage zweier Zeilen fürs Mitscrollen (px ab Beginn der Zeitleiste): [target] wird in den Blick geholt, [anchor] bleibt
 * darüber sichtbar. Kein State — gelesen wird nur, wenn gescrollt werden soll.
 */
private class FollowTops {
    var anchor = 0
    var target = 0
    val anchorRow = Modifier.onGloballyPositioned { anchor = it.positionInParent().y.roundToInt() }
    val targetRow = Modifier.onGloballyPositioned { target = it.positionInParent().y.roundToInt() }

    /** Für die Zeile des Halts [stop] einer Fahrt ([rows]: [followRows]). */
    fun row(rows: Pair<Int, Int>?, stop: Int): Modifier =
        (if (rows?.first == stop) anchorRow else Modifier).then(if (rows?.second == stop) targetRow else Modifier)
}

/**
 * Detailansicht einer Verbindung als Linienverlauf: eine durchgehende Leiste in Linienfarbe mit den Halten als Punkten
 * (Ein-/Ausstieg größer, Zwischenhalte aufklappbar), Soll/Ist-Zeit und Gleis, gepunktete Fußwege, Umstiegszeit. Mit
 * [guidance] ist der Fortschritt zu sehen: passierte Strecke und Halte abgeblendet, der nächste Halt groß mit Ring und
 * hinterlegt; in Fuß- und Warte-Phasen ist der Abschnitt hinterlegt, der gerade dran ist.
 *
 * Scrollt nicht selbst (Aufrufer setzt verticalScroll/Höhe). Mit [scroll] — dem Zustand des verticalScroll direkt um
 * die Zeitleiste — und [guidance] scrollt sie mit: bei jedem Wechsel von nächstem Halt, Abschnitt oder Phase (und beim
 * ersten Anzeigen) rückt der nächste Halt ins obere Drittel ([followScrollTarget]). Dazwischen bleibt die Stellung dem
 * Nutzer überlassen: wer zurückscrollt, wird erst beim nächsten Wechsel wieder mitgenommen.
 */
@Composable
fun TransitTimeline(itinerary: TransitItinerary, guidance: TransitGuidance? = null, modifier: Modifier = Modifier, scroll: ScrollState? = null) {
    val legs = itinerary.legs
    val surface = MaterialTheme.colorScheme.surface
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    val follow = remember { FollowTops() }.takeIf { scroll != null && guidance != null }
    if (follow != null && scroll != null && guidance != null) LaunchedEffect(scroll, guidance.legIndex, guidance.phase, guidance.nextStopIndex) {
        // erst nach dem Layout dieser Zusammensetzung stehen die Zeilen an ihrem neuen Platz
        withFrameNanos { }
        scroll.animateScrollTo(followScrollTarget(follow.target, follow.target - follow.anchor, scroll.viewportSize, scroll.maxValue))
    }
    val arrived = guidance?.phase == TransitPhase.ARRIVED
    fun passed(i: Int) = guidance != null && (i < guidance.legIndex || arrived)
    // Leistenstück des Fußwegs an Stelle i (gegangene Fußwege abgeblendet wie gefahrene Strecke) …
    fun walkRail(i: Int) = Rail(if (passed(i)) dimmed(grey, surface) else grey, walk = true)
    // … bzw. null, wenn an Stelle i kein Fußweg liegt: dann schließt an den Halt nichts an
    fun walkAt(i: Int): Rail? = if (legs.getOrNull(i)?.isTransit == false) walkRail(i) else null
    Column(modifier.fillMaxWidth()) {
        legs.forEachIndexed { i, leg ->
            val here = guidance?.legIndex == i
            val current = here && !arrived
            if (leg.isTransit) {
                RideRows(
                    leg, stopStates(leg, i, guidance), current,
                    walkAbove = walkAt(i - 1),
                    // beginnt der Fußweg danach nicht an diesem Halt (woanders ausgestiegen), hängt er auch nicht an ihm
                    walkBelow = walkAt(i + 1)?.takeIf { legs[i + 1].from.isStop },
                    alightHint = alightHint(legs, i), guidance = guidance, follow = follow
                )
            } else {
                val rail = walkRail(i)
                if (i == 0) EndpointRow(leg.from, leg.startTime, "Start", above = null, below = rail, passed = passed(i))
                val prev = legs.getOrNull(i - 1)?.takeIf { it.isTransit }
                val next = legs.getOrNull(i + 1)?.takeIf { it.isTransit }
                // Woanders ausgestiegen als geplant: die Begleitung hängt den Fußweg von dort an — den Ort eigens nennen,
                // sonst folgte auf den geplanten Ausstieg ein Fußweg, der dort gar nicht beginnt
                if (prev != null && !leg.from.isStop) EndpointRow(leg.from, leg.startTime, "Hier ausgestiegen", above = null, below = rail, passed = passed(i))
                WalkRow(
                    leg, transferSec = if (prev != null && next != null) next.startTime.epochSecond - prev.endTime.epochSecond else null,
                    current = current, rail = rail,
                    modifier = if (here && follow != null) follow.anchorRow.then(follow.targetRow) else Modifier
                )
                if (i == legs.lastIndex) EndpointRow(leg.to, leg.endTime, "Ziel", above = rail, below = null, passed = false)
            }
        }
    }
}

/**
 * Zeile der Zeitleiste: links ihr Stück der Leiste ([drawRail]), rechts der Inhalt. Die Leiste liegt hinter der ganzen
 * Zeile an fester Stelle — Umbruch und Höhe des Inhalts verschieben sie nicht. [highlight]: Zeile hinterlegt.
 */
@Composable
private fun RailRow(
    above: Rail?, below: Rail? = above, dot: Dot? = null, dotColor: Color = Color.Unspecified,
    modifier: Modifier = Modifier, highlight: Boolean = false, content: @Composable () -> Unit
) {
    val surface = MaterialTheme.colorScheme.surface
    val ring = MaterialTheme.colorScheme.onSurface
    val band = MaterialTheme.colorScheme.surfaceVariant
    Row(modifier.fillMaxWidth().drawBehind {
        if (highlight) drawRoundRect(band, Offset(0f, BandInset.toPx()), Size(size.width, size.height - 2 * BandInset.toPx()), CornerRadius(BandCorner.toPx()))
        drawRail(above, below, dot, dotColor, surface, ring)
    }) {
        Spacer(Modifier.width(RailColumn))
        Box(Modifier.weight(1f).padding(end = RowEndPad).padding(vertical = if (highlight) 8.dp else 2.dp)) { content() }
    }
}

/**
 * Ein- oder Ausstieg einer Fahrt ([departure]) mit Zeit, Gleis und Ausfall. Als nächster Halt ([state]) groß mit Ring,
 * hinterlegt, mit [hint] („Hier aussteigen“) und [eta] („in 3 min“); [waiting]: hier wird gerade auf die Fahrt gewartet.
 */
@Composable
private fun StopRow(
    stop: TransitStop, state: StopState, departure: Boolean, leg: TransitLeg, above: Rail?, below: Rail?, dotColor: Color,
    modifier: Modifier, waiting: Boolean = false, hint: String? = null, eta: String? = null
) {
    val next = state == StopState.NEXT
    RailRow(above, below, if (next) Dot.NEXT else Dot.MAJOR, dotColor, modifier, highlight = next || waiting) {
        Row(Modifier.heightIn(min = MajorRow).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stop.name, fontSize = if (next) 18.sp else 16.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (state == StopState.PASSED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    modifier = if (next) Modifier.semantics { contentDescription = "Nächster Halt: ${stop.name}" } else Modifier
                )
                val platform = if (departure) leg.departurePlatform else leg.arrivalPlatform
                val changed = if (departure) leg.platformChanged else leg.arrivalPlatformChanged
                if (platform != null) Text(
                    "Gleis $platform" + if (changed) " (geändert)" else "",
                    fontSize = 13.sp, color = if (changed) LateColor else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (stop.cancelled) Text("Halt entfällt", fontSize = 13.sp, color = LateColor)
                // invertiert wie die übrigen aktiven Elemente der App: fällt in beiden Themes auf, unabhängig von der Linienfarbe
                if (hint != null) Text(
                    hint, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.padding(top = 4.dp).background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
            Column(Modifier.padding(start = 8.dp), horizontalAlignment = Alignment.End) {
                if (departure) TimeWithSchedule(stop.departure ?: leg.startTime, stop.scheduledDeparture ?: leg.scheduledStartTime, stop.zone)
                else TimeWithSchedule(stop.arrival ?: leg.endTime, stop.scheduledArrival ?: leg.scheduledEndTime, stop.zone)
                if (eta != null) Text(eta, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/** Zwischenhalt: kleiner Punkt, Name und Zeit in einer Zeile; als nächster Halt ([state]) wie in [StopRow] groß, hinterlegt und mit [eta]. */
@Composable
private fun MinorStopRow(s: TransitStop, state: StopState, above: Rail, below: Rail, dotColor: Color, eta: String?, modifier: Modifier) {
    val next = state == StopState.NEXT
    RailRow(above, below, if (next) Dot.NEXT else Dot.MINOR, dotColor, modifier, highlight = next) {
        Row(Modifier.heightIn(min = if (next) MajorRow else MinorRow).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
            Text(
                s.name, fontSize = if (next) 18.sp else 13.sp, fontWeight = if (next) FontWeight.Bold else FontWeight.Normal,
                maxLines = if (next) 2 else 1, overflow = TextOverflow.Ellipsis,
                color = when {
                    s.cancelled -> LateColor
                    state == StopState.PASSED -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.weight(1f).then(if (next) Modifier.semantics { contentDescription = "Nächster Halt: ${s.name}" } else Modifier)
            )
            Column(Modifier.padding(start = 8.dp), horizontalAlignment = Alignment.End) {
                Text(
                    s.time?.localTime(s.zone) ?: "", fontSize = if (next) 16.sp else 13.sp, fontWeight = if (next) FontWeight.Bold else FontWeight.Normal,
                    color = if (next) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1
                )
                if (eta != null) Text(eta, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/**
 * Alle Zeilen einer Fahrt: Einstieg, Kopf (Linie, Richtung, [rideSummary]), aufgeklappt je Zwischenhalt eine Zeile,
 * Meldungen, Ausstieg. Die Leiste läuft in einer Breite durch; ihre Farbe wechselt am zuletzt passierten Halt von
 * abgeblendet zur Linienfarbe ([states]: [stopStates]). [walkAbove]/[walkBelow]: Fußweg, der an Ein- bzw. Ausstieg
 * anschließt. [current]: die Begleitung steht an dieser Fahrt — ihre Zwischenhalte sind dann aufgeklappt.
 */
@Composable
private fun RideRows(
    leg: TransitLeg, states: List<StopState>, current: Boolean, walkAbove: Rail?, walkBelow: Rail?,
    alightHint: String, guidance: TransitGuidance?, follow: FollowTops?
) {
    val color = hexColor(lineColorHex(leg))
    val dim = dimmed(color, MaterialTheme.colorScheme.surface)
    val stops = leg.intermediateStops
    val last = states.lastIndex
    // die Fahrt läuft, wenn einer ihrer Halte der nächste ist
    val riding = guidance?.takeIf { StopState.NEXT in states }
    val waiting = current && states[0] == StopState.AHEAD
    // nicht an den Zeiten der Fahrt festgemacht: ein Live-Update klappte sonst wieder zu, was der Nutzer aufgeklappt hat
    var expanded by remember(leg.tripId, current) { mutableStateOf(current) }
    val open = expanded && stops.isNotEmpty()
    // die Strecke bis zu einem passierten Halt ist gefahren
    fun rail(toStop: Int) = Rail(if (states[toStop] == StopState.PASSED) dim else color)
    fun dot(stop: Int) = if (states[stop] == StopState.PASSED) dim else color
    // der Kopf steht für die Strecke bis zum ersten Zwischenhalt, zugeklappt für die ganze Fahrt
    val headRail = rail(if (open) 1 else last)
    val rows = if (follow != null) followRows(states, waiting, open) else null
    fun followAt(stop: Int): Modifier = follow?.row(rows, stop) ?: Modifier
    fun eta(stop: Int): String? = riding?.takeIf { states[stop] == StopState.NEXT }?.let { nextStopEta(leg.allStops[stop], stop == last, it, Instant.now()) }

    StopRow(leg.from, states[0], departure = true, leg, walkAbove, headRail, dot(0), followAt(0), waiting = waiting)
    RailRow(headRail, modifier = followAt(FOLLOW_HEAD)) {
        Column(Modifier.padding(vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LineBadge(leg, fontSize = 15.sp)
                Text(leg.line?.headsign?.let { "Richtung $it" } ?: "", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                DelayLabel(leg.departureDelaySec, leg.isLive, leg.isCancelled, fontSize = 13.sp)
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).let { if (stops.isNotEmpty()) it.clickable { expanded = !expanded } else it },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(rideSummary(leg, riding), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (stops.isNotEmpty()) Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Zwischenhalte ausblenden" else "Zwischenhalte anzeigen",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (open) stops.forEachIndexed { j, s -> MinorStopRow(s, states[j + 1], rail(j + 1), rail(j + 2), dot(j + 1), eta(j + 1), followAt(j + 1)) }
    // Meldungen stehen unter den Zwischenhalten, vor dem Ausstieg
    val alerts = (leg.alerts + leg.from.alerts + leg.to.alerts).distinctBy { it.header }
    if (alerts.isNotEmpty()) RailRow(rail(last)) {
        Column(Modifier.padding(bottom = 6.dp)) {
            alerts.forEach { a ->
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Filled.Warning, contentDescription = "Meldung", tint = WarnColor, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(a.header.ifBlank { a.description }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
    StopRow(leg.to, states[last], departure = false, leg, rail(last), walkBelow, dot(last), followAt(last),
        hint = alightHint.takeIf { states[last] == StopState.NEXT }, eta = eta(last))
}

/**
 * Fortschritt der laufenden Fahrt in einer Zeile fürs Begleit-Panel (ohne die Zeitleiste aufzuklappen): die Linie mit
 * allen Halten als Punkte — passierte Strecke und Halte abgeblendet, der nächste Halt mit Ring. Bei sehr vielen Halten
 * (Punkte lägen aufeinander) nur Einstieg, nächster Halt und Ausstieg.
 */
@Composable
internal fun RideProgressStrip(states: List<StopState>, color: Color, modifier: Modifier = Modifier) {
    if (states.size < 2) return
    val surface = MaterialTheme.colorScheme.surface
    val ring = MaterialTheme.colorScheme.onSurface
    val dim = dimmed(color, surface)
    Box(modifier.fillMaxWidth().height(20.dp).drawBehind {
        val pad = 9.dp.toPx()
        val step = (size.width - 2 * pad) / states.lastIndex
        val y = size.height / 2
        fun at(i: Int) = Offset(pad + i * step, y)
        for (i in 1..states.lastIndex)
            drawLine(if (states[i] == StopState.PASSED) dim else color, at(i - 1), at(i), strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
        val all = step >= 9.dp.toPx()
        states.forEachIndexed { i, s ->
            val end = i == 0 || i == states.lastIndex
            if (s == StopState.NEXT) {
                drawCircle(ring, radius = 9.dp.toPx(), center = at(i))
                drawCircle(color, radius = 6.5.dp.toPx(), center = at(i))
            } else if (all || end) {
                drawCircle(if (s == StopState.PASSED) dim else color, radius = (if (end) 6 else 4).dp.toPx(), center = at(i))
                drawCircle(surface, radius = (if (end) 3 else 2).dp.toPx(), center = at(i))
            }
        }
    })
}

/** Fußweg bzw. Umstieg: gepunktete Leiste [rail]; [current]: dieser Fußweg ist gerade dran. */
@Composable
private fun WalkRow(leg: TransitLeg, transferSec: Long?, current: Boolean, rail: Rail, modifier: Modifier) {
    RailRow(rail, modifier = modifier, highlight = current) {
        Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            LineBadge(leg)
            Spacer(Modifier.width(6.dp))
            val walkMin = Math.round(leg.durationSec / 60.0)
            val parts = mutableListOf<String>()
            if (transferSec != null) parts += "Umstieg ${Math.round(transferSec / 60.0)} min"
            if ((leg.distanceM ?: 0.0) >= 1.0) parts += "$walkMin min Fußweg (${leg.distanceM!!.formatDistance()})"
            else if (transferSec == null) parts += "$walkMin min Fußweg"
            if (leg.walkSteps.any { it.direction == "STAIRS" }) parts += "Treppen"
            if (leg.walkSteps.any { it.direction == "ELEVATOR" }) parts += "Aufzug"
            Text(parts.joinToString(" · "), fontSize = 13.sp,
                color = if (current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Start, Ziel oder der Ort eines ungeplanten Ausstiegs: Punkt im Raster der Halte, in neutraler Farbe; [passed]: der Fußweg ab hier ist gegangen. */
@Composable
private fun EndpointRow(place: TransitStop, time: Instant, label: String, above: Rail?, below: Rail?, passed: Boolean) {
    val c = MaterialTheme.colorScheme.onSurface
    val text = if (passed) MaterialTheme.colorScheme.onSurfaceVariant else c
    RailRow(above, below, Dot.MAJOR, if (passed) dimmed(c, MaterialTheme.colorScheme.surface) else c) {
        Row(Modifier.heightIn(min = MajorRow).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
            Text(if (place.isStop) place.name else label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = text,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(time.localTime(place.zone), fontSize = 16.sp, color = text, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
        }
    }
}

/** Vorschau einer Verbindung, ohne Begleitung. */
@Preview(showBackground = true, widthDp = 380, heightDp = 900)
@Composable
private fun TransitTimelinePreview() {
    DaLangTheme(darkThemeOverride = false) {
        TransitPanelSurface { Column(Modifier.verticalScroll(rememberScrollState())) { TransitTimeline(TransitSamples.itinerary()) } }
    }
}

/** Unterwegs, der nächste Halt ist ein Zwischenhalt. */
@Preview(showBackground = true, widthDp = 380, heightDp = 900)
@Composable
private fun TransitTimelineDarkPreview() {
    DaLangTheme(darkThemeOverride = true) {
        TransitPanelSurface { TransitTimeline(TransitSamples.itinerary(), TransitSamples.guidanceRiding()) }
    }
}

/** Unterwegs, der nächste Halt ist der Ausstieg (mit Umstieg danach); schmal wie die Seitenspalte im Querformat. */
@Preview(showBackground = true, widthDp = 360, heightDp = 900)
@Composable
private fun TransitTimelineAlightPreview() {
    DaLangTheme(darkThemeOverride = false) {
        val g = TransitSamples.guidanceRiding()
        TransitPanelSurface {
            TransitTimeline(TransitSamples.itinerary(), g.copy(nextStopIndex = g.currentLeg.allStops.lastIndex, remainingStops = 1, secondsToAlight = 90))
        }
    }
}

/** Nach der letzten Fahrt: Fußweg zum Ziel, alles davor abgeblendet. */
@Preview(showBackground = true, widthDp = 380, heightDp = 900)
@Composable
private fun TransitTimelineWalkPreview() {
    DaLangTheme(darkThemeOverride = true) {
        val itinerary = TransitSamples.itinerary()
        TransitPanelSurface {
            TransitTimeline(itinerary, TransitSamples.guidanceRiding().copy(
                phase = TransitPhase.WALK_TO_DESTINATION, legIndex = itinerary.legs.lastIndex, nextStopIndex = null))
        }
    }
}
