package de.dalang.nav.ui.transit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.DirectionsBoat
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.Subway
import androidx.compose.material.icons.filled.Train
import androidx.compose.material.icons.filled.Tram
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.transit.TransitLeg
import de.dalang.nav.transit.TransitMode
import de.dalang.nav.transit.localTime
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Verspätung/Ausfall: rot, pünktlich (live): grün — auf hellem und dunklem Grund lesbar. */
internal val LateColor = Color(0xFFE53935)
internal val OnTimeColor = Color(0xFF43A047)
internal val WarnColor = Color(0xFFF57C00)
/** Hinweis der Vorschau, wenn sie ohne frischen Fix ab der letzten bekannten Position gerechnet hat. */
internal const val APPROX_START_HINT = "Ungefährer Standort (kein GPS): Start ab der letzten bekannten Position"

/** Linienfarbe aus den Daten, sonst je Verkehrsmittel (wie im MVV-Liniennetz grob üblich). */
fun lineColorHex(leg: TransitLeg): String = leg.line?.color ?: when (leg.mode) {
    TransitMode.SUBURBAN -> "#408335"
    TransitMode.SUBWAY -> "#0065AE"
    TransitMode.TRAM -> "#D82020"
    TransitMode.BUS -> "#00586A"
    TransitMode.REGIONAL, TransitMode.LONG_DISTANCE -> "#E30613"
    TransitMode.FERRY -> "#0089C4"
    TransitMode.WALK, TransitMode.OTHER -> "#666666"
}

internal fun hexColor(hex: String): Color = Color(android.graphics.Color.parseColor(hex))

internal fun modeIcon(mode: TransitMode): ImageVector = when (mode) {
    TransitMode.WALK -> Icons.AutoMirrored.Filled.DirectionsWalk
    TransitMode.BUS -> Icons.Filled.DirectionsBus
    TransitMode.TRAM -> Icons.Filled.Tram
    TransitMode.SUBWAY -> Icons.Filled.Subway
    TransitMode.FERRY -> Icons.Filled.DirectionsBoat
    else -> Icons.Filled.Train
}

/** Linien-Abzeichen (Linienname in den Farben der Linie), Fußweg nur als Symbol. */
@Composable
fun LineBadge(leg: TransitLeg, modifier: Modifier = Modifier, fontSize: TextUnit = 14.sp) {
    if (!leg.isTransit) {
        Icon(modeIcon(leg.mode), contentDescription = "Fußweg", tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.size((fontSize.value + 6).dp))
        return
    }
    val bg = hexColor(lineColorHex(leg))
    val fg = leg.line?.textColor?.let(::hexColor) ?: if (bg.luminance() > 0.5f) Color.Black else Color.White
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(modeIcon(leg.mode), contentDescription = leg.mode.label, tint = fg, modifier = Modifier.size((fontSize.value + 2).dp))
        Text(leg.line?.name ?: leg.mode.label, color = fg, fontSize = fontSize, fontWeight = FontWeight.Bold, maxLines = 1,
            textDecoration = if (leg.isCancelled) TextDecoration.LineThrough else null)
    }
}

private fun Color.luminance(): Float = 0.299f * red + 0.587f * green + 0.114f * blue

/**
 * Text von [DelayLabel]: „fällt aus“, „+3“, „-2“; ohne Abweichung „pünktlich“ nur bei echter Echtzeit des Anbieters
 * ([live]: Prognose/Beobachtung bzw. Echtzeit-Overlay) — sonst „laut Fahrplan“: niemand hat die Fahrt bestätigt.
 */
internal fun delayLabelText(delaySec: Long?, live: Boolean, cancelled: Boolean = false): String {
    val min = delaySec?.let { Math.round(it / 60.0) } ?: 0L
    return when {
        cancelled -> "fällt aus"
        min > 0 -> "+$min"
        min < 0 -> "$min"
        live -> "pünktlich"
        else -> "laut Fahrplan"
    }
}

/** „+3“ und „fällt aus“ rot, „pünktlich“ grün, „laut Fahrplan“ dezent ([delayLabelText]). */
@Composable
fun DelayLabel(delaySec: Long?, live: Boolean, cancelled: Boolean = false, fontSize: TextUnit = 14.sp) {
    when (val text = delayLabelText(delaySec, live, cancelled)) {
        "pünktlich" -> Text(text, color = OnTimeColor, fontSize = fontSize)
        "laut Fahrplan" -> Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = fontSize * 0.8f, maxLines = 1)
        else -> Text(text, color = if (text.startsWith("-")) WarnColor else LateColor, fontSize = fontSize, fontWeight = FontWeight.Bold)
    }
}

/** Ist-Zeit; bei Abweichung zusätzlich die Soll-Zeit durchgestrichen. */
@Composable
fun TimeWithSchedule(time: Instant?, scheduled: Instant?, zone: ZoneId, fontSize: TextUnit = 16.sp, bold: Boolean = true) {
    if (time == null) return
    val changed = scheduled != null && Math.abs(time.epochSecond - scheduled.epochSecond) >= 60
    Column(horizontalAlignment = Alignment.End) {
        Text(time.localTime(zone), fontSize = fontSize, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            color = if (changed) LateColor else MaterialTheme.colorScheme.onSurface, maxLines = 1)
        if (changed) Text(scheduled!!.localTime(zone), fontSize = (fontSize.value * 0.75f).sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textDecoration = TextDecoration.LineThrough, maxLines = 1)
    }
}

private val OTHER_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d.M.", Locale.GERMAN)

/** „Mo. 3.2.“, wenn [time] nicht am Tag von [now] liegt (Ortszeit der Haltestelle), sonst null. */
fun otherDayLabel(time: Instant, zone: ZoneId, now: Instant = Instant.now()): String? {
    val day = time.atZone(zone).toLocalDate()
    return if (day == now.atZone(zone).toLocalDate()) null else OTHER_DAY.format(day)
}

/** „5 min“, „jetzt“ bzw. „1 h 05“. */
fun countdownLabel(seconds: Long): String {
    val m = Math.floorDiv(seconds, 60L)
    return when {
        m <= 0 -> "jetzt"
        m >= 60 -> "${m / 60} h ${"%02d".format(m % 60)}"
        else -> "$m min"
    }
}

/**
 * Panel-Hülle wie [de.dalang.nav.ui.components.NavigationPanel]: oben gerundet, bis zum Bildschirmrand, Navigationsleiste innen.
 * [side] = Querformat-Spalte wie Routenvorschau/Ladeanzeige: 360 dp breit, neben Notch/Statusleiste.
 */
@Composable
fun TransitPanelSurface(modifier: Modifier = Modifier, side: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val navBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        modifier = modifier
            .then(if (side) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Top)).width(360.dp)
                else Modifier.fillMaxWidth())
            .shadow(8.dp, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp + navBar),
        content = content
    )
}
