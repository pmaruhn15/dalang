package de.dalang.nav.ui.transit

import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.navigation.RouteAlternatives
import de.dalang.nav.transit.DEFAULT_ZONE
import de.dalang.nav.transit.TransitController
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.transit.TransitPaging
import de.dalang.nav.transit.TransitTime
import de.dalang.nav.transit.localTime
import de.dalang.nav.ui.theme.DaLangTheme
import java.time.Instant

const val TRANSITOUS_SOURCES_URL = "https://transitous.org/sources/"

/**
 * ÖPNV-Inhalt der Routenvorschau: Verbindungsliste (Tippen wählt, erneutes Tippen öffnet die Zeitleiste),
 * früher/später, Begleitung starten. Gehört in den Vorschau-Container (NavigationPanel bzw. [TransitPanelSurface]).
 */
@Composable
fun TransitPreviewContent(
    destinationName: String?,
    itineraries: List<TransitItinerary>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onEarlier: (() -> Unit)? = null,
    onLater: (() -> Unit)? = null,
    loading: Boolean = false,
    error: String? = null,
    /** Gerade läuft „Früher“ bzw. „Später“. */
    paging: TransitPaging? = null,
    time: TransitTime = TransitTime.Now,
    /** Zeitwahl (Jetzt / Abfahrt um / Ankunft um); null = keine Zeile. */
    onTime: ((TransitTime) -> Unit)? = null,
    /** Zeitleiste der gewählten Verbindung statt der Liste. Der Zustand liegt beim Aufrufer, damit „Zurück“ sie schließen kann. */
    showDetail: Boolean = false,
    /** Zeitleiste öffnen (true: zweiter Tipp auf die gewählte Karte) bzw. zurück zur Liste (false). */
    onDetail: (Boolean) -> Unit = {},
    waitingForGps: Boolean = false,
    /** Gesucht ab der letzten bekannten Position (kein frischer Fix). */
    approximateOrigin: Boolean = false,
    realtimeSources: List<String> = emptyList(),
    realtimeUnavailable: Boolean = false,
    listMaxHeight: Dp = 420.dp,
    /** Querformat-Spalte: Aktionszeile unten fest, der Rest (samt [header] und Quellenzeile) scrollt darüber. */
    pinActions: Boolean = false,
    /** Über dem Ziel, im scrollenden Teil (Umschalter der Verkehrsmittel). */
    header: @Composable () -> Unit = {}
) {
    val selected = itineraries.getOrNull(selectedIndex.coerceIn(0, (itineraries.size - 1).coerceAtLeast(0)))

    Column {
        // Querformat ([pinActions]): die Spalte ist niedrig — alles über der Aktionszeile scrollt, „Begleitung starten“
        // bleibt unten stehen (vorher scrollte das ganze Panel und der Knopf lag unter dem sichtbaren Bereich)
        Column(if (pinActions) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier) {
            header()
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showDetail) {
                    TextButton(onClick = { onDetail(false) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Alle Verbindungen", color = MaterialTheme.colorScheme.onSurface)
                    }
                } else {
                    Text(destinationName ?: "Ziel", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, modifier = Modifier.weight(1f))
                }
            }
            if (onTime != null && !showDetail) TimeRow(time, onTime)
            if (approximateOrigin && !showDetail) Text(
                APPROX_START_HINT, fontSize = 13.sp, color = WarnColor,
                modifier = Modifier.padding(top = 6.dp)
            )
            Spacer(Modifier.height(8.dp))

            when {
                error != null && itineraries.isEmpty() -> Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp))
                showDetail && selected != null -> Column(Modifier.heightIn(max = listMaxHeight).verticalScroll(rememberScrollState())) {
                    TransitTimeline(selected)
                }
                else -> TransitConnectionList(
                    itineraries = itineraries,
                    selectedIndex = selectedIndex,
                    onSelect = { i -> if (i == selectedIndex) onDetail(true) else onSelect(i) },
                    onEarlier = onEarlier,
                    onLater = onLater,
                    paging = paging,
                    modifier = Modifier.heightIn(max = listMaxHeight)
                )
            }

            if (loading && itineraries.isEmpty()) {
                Text(if (waitingForGps) "Warte auf GPS …" else "Verbindungen werden gesucht …", color = MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface)
            }
            if (error != null && itineraries.isNotEmpty()) {
                Text(error, fontSize = 13.sp, color = LateColor, modifier = Modifier.padding(top = 4.dp))
            }
            if (pinActions) TransitAttribution(realtimeSources, realtimeUnavailable)
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = onCancel,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(56.dp)
            ) { Icon(Icons.Filled.Close, contentDescription = "Abbrechen", modifier = Modifier.size(28.dp)) }
            Button(
                onClick = onStart,
                enabled = selected != null && !selected.isCancelled,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).height(56.dp)
            ) { Text("Begleitung starten", fontSize = 18.sp) }
        }
        if (!pinActions) TransitAttribution(realtimeSources, realtimeUnavailable)
    }
}

/**
 * Zeitwahl: ab jetzt, Abfahrt um, Ankunft um. Uhrzeit über den System-Dialog; eine schon vergangene Uhrzeit meint morgen
 * ([TransitController.nextOccurrence]).
 */
@Composable
private fun TimeRow(time: TransitTime, onTime: (TransitTime) -> Unit) {
    val context = LocalContext.current
    fun pick(arrive: Boolean) {
        val shown = ((time as? TransitTime.DepartAt)?.time ?: (time as? TransitTime.ArriveBy)?.time ?: Instant.now()).atZone(DEFAULT_ZONE)
        TimePickerDialog(context, { _, h, m ->
            val t = TransitController.nextOccurrence(h, m, Instant.now())
            onTime(if (arrive) TransitTime.ArriveBy(t) else TransitTime.DepartAt(t))
        }, shown.hour, shown.minute, true).show()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        TimeChip("Jetzt", time is TransitTime.Now, Modifier.weight(1f)) { onTime(TransitTime.Now) }
        // an einem anderen Tag (Uhrzeit heute schon vorbei = morgen): Wochentag dazu
        fun at(t: Instant) = listOfNotNull(otherDayLabel(t, DEFAULT_ZONE)?.substringBefore(' '), t.localTime()).joinToString(" ")
        TimeChip((time as? TransitTime.DepartAt)?.let { "Ab ${at(it.time)}" } ?: "Abfahrt um", time is TransitTime.DepartAt, Modifier.weight(1.3f)) { pick(false) }
        TimeChip((time as? TransitTime.ArriveBy)?.let { "An ${at(it.time)}" } ?: "Ankunft um", time is TransitTime.ArriveBy, Modifier.weight(1.3f)) { pick(true) }
    }
}

/** Wie die Felder des Modus-Umschalters: gewählt = invertiert, 48 dp hoch. */
@Composable
private fun TimeChip(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Text(
        label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        color = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 13.dp)
    )
}

internal fun attributionText(realtimeSources: List<String>, realtimeUnavailable: Boolean) =
    "Fahrplan: Transitous · Datenquellen · © OpenStreetMap" + when {
        realtimeSources.isNotEmpty() -> " · Echtzeit: ${realtimeSources.joinToString()}"
        realtimeUnavailable -> " · Echtzeit gerade nicht verfügbar"
        else -> ""
    }

/**
 * Pflicht-Attribution laut transitous.org/api: sichtbarer Link auf die Datenquellen. [realtimeSources]: Anbieter des
 * Echtzeit-Overlays, deren Daten gerade angezeigt werden.
 */
@Composable
fun TransitAttribution(realtimeSources: List<String> = emptyList(), realtimeUnavailable: Boolean = false) {
    val uri = LocalUriHandler.current
    Text(
        attributionText(realtimeSources, realtimeUnavailable),
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textDecoration = TextDecoration.Underline,
        // 48 dp hohes Tipp-Ziel; ohne Browser (bzw. ohne App für den Link) passiert nichts statt eines Absturzes
        modifier = Modifier
            .padding(top = 4.dp)
            .fillMaxWidth()
            .clickable { runCatching { uri.openUri(TRANSITOUS_SOURCES_URL) } }
            .heightIn(min = 48.dp)
            .wrapContentHeight(Alignment.CenterVertically)
    )
}

/** Verbindungsliste: Abfahrt–Ankunft, Dauer, Umstiege, Linien, Echtzeit, Gleis; früher/später an den Enden. */
@Composable
fun TransitConnectionList(
    itineraries: List<TransitItinerary>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onEarlier: (() -> Unit)? = null,
    onLater: (() -> Unit)? = null,
    paging: TransitPaging? = null
) {
    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onEarlier != null) item { PageButton("Früher", paging == TransitPaging.EARLIER, paging == null, onEarlier) }
        // Schlüssel je Verbindung: nach „Früher“ bleibt die Liste stehen, statt um die neuen Einträge zu springen
        itemsIndexed(itineraries, key = { _, it -> connectionKey(it) }) { i, it -> ConnectionCard(it, i == selectedIndex) { onSelect(i) } }
        if (onLater != null) item { PageButton("Später", paging == TransitPaging.LATER, paging == null, onLater) }
    }
}

@Composable
private fun PageButton(text: String, loading: Boolean, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier = Modifier.fillMaxWidth().height(48.dp)
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurface)
        else Text(text)
    }
}

/** Eindeutig je Verbindung der Liste (der Controller zeigt jede Fahrtenfolge nur einmal). */
internal fun connectionKey(it: TransitItinerary): String =
    it.transitLegs.joinToString("|") { l -> "${l.tripId}/${l.from.name}/${l.to.name}" } + "@" + it.startTime.epochSecond

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionCard(itin: TransitItinerary, selected: Boolean, onClick: () -> Unit) {
    val fg = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
    val fgDim = fg.copy(alpha = 0.75f)
    val first = itin.firstTransitLeg
    val zone = itin.legs.first().from.zone
    val day = otherDayLabel(itin.startTime, zone)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 72.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        // Abfahrt nicht heute (Suche für morgen, Nachtverbindung): Datum dazu, sonst liest man 8:02 als heute
        if (day != null) Text(day, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = fgDim)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${itin.startTime.localTime(zone)} – ${itin.endTime.localTime(zone)}", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                color = fg, modifier = Modifier.weight(1f),
                textDecoration = if (itin.isCancelled) TextDecoration.LineThrough else null)
            Text(RouteAlternatives.durationLabel(itin.durationSec.toDouble()), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = fg)
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // viele Umstiege: Abzeichen brechen um, statt die Verspätung aus der Karte zu schieben
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itin.transitLegs.forEachIndexed { n, leg ->
                    if (n > 0) Text("›", color = fgDim, modifier = Modifier.align(Alignment.CenterVertically))
                    LineBadge(leg, Modifier.align(Alignment.CenterVertically))
                }
            }
            Spacer(Modifier.width(8.dp))
            first?.let { f -> DelayLabel(f.departureDelaySec, f.isLive, itin.isCancelled) }
        }
        if (first != null) {
            Spacer(Modifier.height(4.dp))
            val parts = listOfNotNull(
                "ab ${first.from.name} ${first.startTime.localTime(first.from.zone)}",
                first.departurePlatform?.let { p -> "Gl. $p" },
                when (itin.transfers) { 0 -> "direkt"; 1 -> "1 Umstieg"; else -> "${itin.transfers} Umstiege" }
            )
            Text(parts.joinToString(" · "), fontSize = 13.sp, color = fgDim, maxLines = 1)
        }
    }
}

@Preview(showBackground = true, widthDp = 380)
@Composable
private fun TransitPreviewContentPreview() {
    DaLangTheme(darkThemeOverride = false) {
        TransitPanelSurface {
            TransitPreviewContent("Neustadt", TransitSamples.plan(), 0, {}, {}, {}, onEarlier = {}, onLater = {})
        }
    }
}

@Preview(showBackground = true, widthDp = 380)
@Composable
private fun TransitConnectionListDarkPreview() {
    DaLangTheme(darkThemeOverride = true) {
        TransitPanelSurface { TransitConnectionList(TransitSamples.plan(), 1, {}, onLater = {}) }
    }
}
