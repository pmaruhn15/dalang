package de.dalang.nav.ui.components

import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.res.Configuration
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DirectionsBike
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.DirectionsTransit
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.dalang.nav.R
import de.dalang.nav.navigation.*
import de.dalang.nav.ui.transit.APPROX_START_HINT
import de.dalang.nav.ui.transit.WarnColor
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun NavigationPanel(
    state: NavigationState,
    onStartNavigation: () -> Unit,
    onStopNavigation: () -> Unit,
    onCancelRoute: () -> Unit = {},
    onMcDonaldsClick: () -> Unit = {},
    onGasStationClick: () -> Unit = {},
    isMcDonaldsLoading: Boolean = false,
    selectedRouteIndex: Int = 0,
    onSelectRoute: (Int) -> Unit = {},
    rerouteOffer: RerouteOffer? = null,
    onKeepRoute: () -> Unit = {},
    travelMode: TravelMode = TravelMode.CAR,
    onSelectMode: (TravelMode) -> Unit = {},
    speedKmh: Int? = null,
    progressByTime: Boolean = true,
    onDriveBarSize: (IntSize) -> Unit = {},
    modifier: Modifier = Modifier
) {
    // Get navigation bar height for bottom padding
    val navigationBarHeight = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    AnimatedVisibility(
        visible = state.route != null,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = modifier
    ) {
        if (state.isNavigating) DriveBar(
            state = state,
            onStop = onStopNavigation,
            onMcDonaldsClick = onMcDonaldsClick,
            onGasStationClick = onGasStationClick,
            isMcDonaldsLoading = isMcDonaldsLoading,
            travelMode = travelMode,
            rerouteOffer = rerouteOffer,
            onKeepRoute = onKeepRoute,
            speedKmh = speedKmh,
            progressByTime = progressByTime,
            bottomInset = navigationBarHeight,
            onBarSize = onDriveBarSize
        ) else if (state.route != null) Column(
            modifier = Modifier
                .routePanel(side = isLandscape(), scroll = false)  // die Vorschau scrollt in sich
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp + navigationBarHeight)
        ) {
            // Routenvorschau (swipe zum Abbrechen)
            RoutePreviewContent(
                state = state,
                onStart = onStartNavigation,
                onCancel = onCancelRoute,
                selectedRouteIndex = selectedRouteIndex,
                onSelectRoute = onSelectRoute,
                travelMode = travelMode,
                onSelectMode = onSelectMode
            )
        }
    }
}

@Composable
private fun isLandscape() = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

/**
 * Wo Vorschau und Ladeanzeige sitzen. Hochformat: unten über die ganze Breite. Querformat: als schmale Spalte unten
 * links — über die volle Breite deckte die Vorschau (mit Umschalter noch höher) die Karte fast ganz zu, und der
 * Debug-Button rechts lag auf den Routenkarten. Die Fahrt-Anzeige ([DriveBar]) sitzt in beiden Lagen unten in der Mitte.
 */
@Composable
fun routePanelAlignment(isNavigating: Boolean): Alignment =
    if (isLandscape() && !isNavigating) Alignment.BottomStart else Alignment.BottomCenter

/** Fläche des Panels; [side] = Querformat-Spalte: feste Breite, neben Notch/Statusleiste, bei wenig Höhe scrollbar. */
@Composable
private fun Modifier.routePanel(side: Boolean, scroll: Boolean = side): Modifier {
    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val base = if (side) {
        windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Top)).width(360.dp)
    } else fillMaxWidth()
    return base.shadow(8.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surface)
        .then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
}

private val TravelMode.icon: ImageVector
    get() = when (this) {
        TravelMode.CAR -> Icons.Filled.DirectionsCar
        TravelMode.BIKE -> Icons.Filled.DirectionsBike
        TravelMode.TRANSIT -> Icons.Filled.DirectionsTransit
        TravelMode.WALK -> Icons.Filled.DirectionsWalk
    }

/**
 * Umschalter Auto | Rad | (ÖPNV) | Zu Fuß in Ladeanzeige und Vorschau, im Stil der Routenkarten (gewählt = invertiert).
 * Felder 56 dp hoch über die volle Panelbreite: mit Handschuh/am Lenker treffbar, Icon über Beschriftung passt auch
 * mit vier Einträgen. Angeboten wird, was [TravelMode.selectable] liefert (ÖPNV erst mit TRANSIT_ENABLED).
 * Querformat: einzeilig (Icon neben Beschriftung, 44 dp) — dort zählt jede Zeile Höhe.
 */
@Composable
fun ModeSwitcher(selected: TravelMode, onSelect: (TravelMode) -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    val compact = isLandscape()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), shape)
            .selectableGroup()
    ) {
        TravelMode.selectable.forEach { mode ->
            val isSel = mode == selected
            val fg = if (isSel) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
            val item = Modifier
                .weight(1f)
                .height(if (compact) 44.dp else 56.dp)
                .background(if (isSel) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface)
                .selectable(selected = isSel, role = Role.Tab) { onSelect(mode) }
            val label = @Composable {
                Text(mode.label, fontSize = 13.sp, fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium, color = fg, maxLines = 1)
            }
            if (compact) Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically, modifier = item) {
                Icon(mode.icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(4.dp))
                label()
            } else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center, modifier = item) {
                Icon(mode.icon, contentDescription = null, tint = fg, modifier = Modifier.size(24.dp))
                label()
            }
        }
    }
}

/**
 * Nächstes Manöver oben über der Karte: Pfeil und Entfernung, darunter die Schildzeile ([RouteStep.sign]) bzw. der
 * Straßenname, darunter die Spuren. Oben, weil der Blick beim Fahren dort zuerst hinfällt; die Ankunft bleibt unten
 * ([DriveBar]). Querformat: schmale Karte oben links, die Höhe gehört dort der Karte.
 */
@Composable
fun ManeuverBanner(state: NavigationState, travelMode: TravelMode, modifier: Modifier = Modifier) {
    if (!state.isNavigating || state.route == null) return
    // Zeige das nächste RELEVANTE Manöver (überspringt "Geradeaus" auf Landstraßen etc.)
    val displayStep = state.nextRelevantStep ?: state.currentStep
    val distanceToDisplay = state.distanceToNextRelevantStep()
    // Falschfahrt / Neuberechnung: statt des (veralteten) Manövers ein Hinweis, Icon nur bei "Bitte wenden"
    val notice = when {
        state.wrongWay -> R.drawable.ic_turn_uturn to "Bitte wenden"
        state.offRoute -> null to "Route wird neu berechnet"
        // zu Fuß ohne Route in Gehrichtung: die Linie ist nur die Richtung, der Rest unten die Luftlinie
        state.route.beeline -> null to "Luftlinie zum Ziel"
        else -> null
    }
    // Spuren zusammen mit der ersten Voransage (nach Straßentyp), nicht schon weit vor dem Manöver.
    val lanes = displayStep?.laneInfo?.takeIf {
        travelMode == TravelMode.CAR && notice == null && it.lanes.isNotEmpty() &&
            distanceToDisplay <= lanesShownFromM(state.currentStep, displayStep)
    }
    // Manöver noch weit weg: erst die Straße, auf der man bleibt, dann kurz, was danach kommt
    val stay = if (notice == null) stayOnRoadLine(state.currentStep, state.nextRelevantStep, distanceToDisplay) else null
    val shape = RoundedCornerShape(20.dp)
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .then(
                if (isLandscape()) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Top)).width(360.dp)
                else Modifier.statusBarsPadding().fillMaxWidth()
            )
            .padding(8.dp)
            .shadow(8.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surface)
            .pointerInput(Unit) {}  // Berührungen gehören der Anzeige, nicht der Karte darunter
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (notice != null) {
                notice.first?.let {
                    Image(painterResource(id = it), contentDescription = null, modifier = Modifier.size(56.dp), colorFilter = ColorFilter.tint(onSurface))
                    Spacer(modifier = Modifier.width(12.dp))
                }
                Text(notice.second, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = onSurface, modifier = Modifier.weight(1f))
            } else {
                if (stay == null && displayStep.isRoundabout() && displayStep?.maneuver?.exit != null) {
                    RoundaboutVisualization(
                        exitNumber = displayStep.maneuver.exit,
                        color = onSurface,
                        turnAngleDeg = state.computeRoundaboutTurnAngleDeg()
                    )
                } else {
                    Image(
                        painter = painterResource(id = if (stay != null) R.drawable.ic_turn_straight else getTurnIconRes(displayStep)),
                        contentDescription = "Richtung",
                        modifier = Modifier.size(56.dp),
                        colorFilter = ColorFilter.tint(onSurface)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(distanceToDisplay.formatDistance(), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = onSurface)
                    // Wohin: am Ziel dessen Name, sonst was auf dem Schild steht, sonst die Straße. Zwei Nummern und zwei
                    // Ziele brauchen eine zweite Zeile
                    val towards = stay ?: if (displayStep?.maneuver?.type == "arrive") state.destinationName else displayStep?.sign ?: displayStep?.streetName()
                    if (!towards.isNullOrBlank()) Text(
                        towards, fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = onSurface,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        // Eigene Zeile über die volle Breite, damit auch 4–6 Spuren hineinpassen
        if (lanes != null) LaneGuidancePanel(laneInfo = lanes, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

/**
 * Fahrt-Anzeige unten: eine schwebende Kapsel statt einer Leiste über die ganze Breite — die Karte reicht bis an den
 * Rand. Tippen blendet die Aktionen einige Sekunden ein; links über der Kapsel steht das eigene Tempo ([speedKmh],
 * null = keins zeigen). [onBarSize] meldet, was die Kapsel samt Abstand zum unteren Rand von der Karte verdeckt, dazu
 * ein Umleitungsangebot darüber: Tempo und Aktionen stehen am Rand bzw. nur kurz und zählen dafür nicht.
 */
@Composable
private fun DriveBar(
    state: NavigationState,
    onStop: () -> Unit,
    onMcDonaldsClick: () -> Unit,
    onGasStationClick: () -> Unit,
    isMcDonaldsLoading: Boolean,
    travelMode: TravelMode,
    rerouteOffer: RerouteOffer?,
    onKeepRoute: () -> Unit,
    speedKmh: Int?,
    progressByTime: Boolean,
    bottomInset: Dp,
    onBarSize: (IntSize) -> Unit
) {
    var isExpanded by remember { mutableStateOf(false) }
    // Aktionen blenden sich von selbst wieder aus
    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            delay(5000L)
            isExpanded = false
        }
    }
    val surface = MaterialTheme.colorScheme.surface
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(visible = isExpanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Row(
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Drive-in und Tankstelle als Zwischenziel: nur Auto
                if (travelMode == TravelMode.CAR) {
                    DriveAction("Drive-in", surface, onSurface, R.drawable.ic_mcdonalds, loading = isMcDonaldsLoading) {
                        onMcDonaldsClick()
                        isExpanded = false
                    }
                    DriveAction("Tanken", surface, onSurface, R.drawable.ic_gas_station) {
                        onGasStationClick()
                        isExpanded = false
                    }
                }
                DriveAction("Beenden", MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError, onClick = onStop)
            }
        }
        // solange ein Umleitungsangebot läuft oder die Aktionen offen sind, kein Tempo: beides braucht die Höhe,
        // sonst läge es über der eigenen Position
        if (speedKmh != null && rerouteOffer == null && !isExpanded) Column(
            modifier = Modifier
                .align(Alignment.Start)
                .padding(start = 12.dp, bottom = 10.dp)
                .shadow(6.dp, CircleShape).clip(CircleShape).background(surface)
                .size(66.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("$speedKmh", fontSize = 25.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, color = onSurface)
            Text("km/h", fontSize = 11.sp, lineHeight = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(
            modifier = Modifier.onSizeChanged(onBarSize).padding(start = 8.dp, end = 8.dp, bottom = bottomInset + 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (rerouteOffer != null) {
                val shape = RoundedCornerShape(20.dp)
                Box(
                    modifier = Modifier
                        .padding(bottom = 10.dp)
                        .shadow(8.dp, shape).clip(shape).background(surface)
                        .pointerInput(Unit) {}  // Berührungen gehören dem Angebot, nicht der Karte darunter
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                ) { RerouteOfferCard(rerouteOffer, onKeepRoute) }
            }
            TripPill(state, travelMode, progressByTime, onClick = { isExpanded = !isExpanded })
        }
    }
}

/** Aktion über der Kapsel: Symbol und ein Wort, alle gleich breit. */
@Composable
private fun RowScope.DriveAction(
    label: String, container: Color, content: Color, iconRes: Int? = null, loading: Boolean = false, onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = !loading,
        colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp),
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 6.dp),
        modifier = Modifier.weight(1f).height(52.dp)
    ) {
        if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = content, strokeWidth = 2.dp)
        } else {
            if (iconRes != null) {
                Image(painterResource(id = iconRes), contentDescription = null, modifier = Modifier.size(20.dp), colorFilter = ColorFilter.tint(content))
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
    }
}

/**
 * Kapsel der Fahrt-Anzeige: Ankunft, Zeitverlust voraus („+6 min“, nur wenn es einen gibt), Restzeit, Reststrecke.
 * Ihre Unterkante ist die Strecke ([TripBand]): gefahrener Teil, eigene Position, Stau, Zwischenziel. In der
 * Gegenfarbe der Karte, damit sie ohne Rahmen vor ihr steht.
 */
@Composable
private fun TripPill(state: NavigationState, travelMode: TravelMode, byTime: Boolean, onClick: () -> Unit) {
    val route = state.route ?: return
    val scale = remember(route, byTime) { TripScale(route, byTime) }
    val band = scale.band(state.totalDistanceRemaining)
    val delayMin = Math.round(band.delayS / 60.0).toInt()
    val bg = MaterialTheme.colorScheme.onSurface
    val fg = MaterialTheme.colorScheme.surface
    // Signalfarben passend zum Grund der Kapsel: auf dunklem hell, auf hellem dunkel
    val onDark = bg.luminance() < 0.5f
    val warn = if (onDark) Color(0xFFFFB84D) else Color(0xFFB26A00)
    val jam = if (onDark) Color(0xFFFF6B5E) else Color(0xFFD0312D)
    val free = if (onDark) Color(0xFF5BD68D) else Color(0xFF1B8A4B)
    val etaFormat = remember { SimpleDateFormat("HH:mm", Locale.GERMANY) }
    val eta = remember(state.totalTimeRemaining) {
        etaFormat.format(Calendar.getInstance().apply { add(Calendar.SECOND, state.totalTimeRemaining.toInt()) }.time)
    }
    Row(
        modifier = Modifier
            .shadow(8.dp, CircleShape).clip(CircleShape).background(bg)
            .clickable(onClickLabel = "Aktionen", onClick = onClick)
            .padding(start = 24.dp, end = 24.dp, top = 12.dp)
            .shrinkToFit()
            .drawBehind {
                val y = size.height - 10.dp.toPx()
                val w = 4.dp.toPx()
                fun x(share: Float) = share.coerceIn(0f, 1f) * size.width
                drawLine(fg.copy(alpha = 0.28f), Offset(0f, y), Offset(size.width, y), w, StrokeCap.Round)
                // auch ein kurzer Stau bleibt als Strich sichtbar
                band.jams.forEach { drawLine(jam, Offset(x(it.start), y), Offset(maxOf(x(it.endInclusive), x(it.start) + 3.dp.toPx()), y), w) }
                drawLine(fg, Offset(0f, y), Offset(x(band.progress), y), w, StrokeCap.Round)
                band.stop?.let {
                    drawCircle(bg, 5.dp.toPx(), Offset(x(it), y))
                    drawCircle(fg, 4.dp.toPx(), Offset(x(it), y), style = Stroke(2.dp.toPx()))
                }
                drawCircle(fg, 5.dp.toPx(), Offset(x(band.progress), y))
            }
            .padding(bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Auto: Punkt für die Verkehrslage voraus; Rad/Fuß: der Modus
        if (travelMode == TravelMode.CAR) Box(modifier = Modifier.size(10.dp).background(if (delayMin > 0) warn else free, CircleShape))
        else Icon(travelMode.icon, contentDescription = travelMode.label, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Text(eta, fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, color = if (delayMin > 0) warn else fg, maxLines = 1, softWrap = false)
        if (delayMin > 0) {
            Spacer(modifier = Modifier.width(6.dp))
            Text("+$delayMin min", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = warn, maxLines = 1, softWrap = false)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Box(modifier = Modifier.size(1.dp, 24.dp).background(fg.copy(alpha = 0.3f)))
        Spacer(modifier = Modifier.width(12.dp))
        val rest = fg.copy(alpha = 0.85f)
        Text(RouteAlternatives.durationLabel(state.totalTimeRemaining), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = rest, maxLines = 1, softWrap = false)
        Spacer(modifier = Modifier.width(12.dp))
        Text(state.totalDistanceRemaining.formatDistance(), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = rest, maxLines = 1, softWrap = false)
    }
}

/**
 * Verkleinert den Inhalt gleichmäßig, statt ihn abzuschneiden oder umzubrechen, wenn er breiter ist als der Platz
 * (lange Werte, schmaler Bildschirm, große Schrift).
 */
private fun Modifier.shrinkToFit(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints(maxHeight = constraints.maxHeight))
    val scale = minOf(1f, constraints.maxWidth.toFloat() / placeable.width.coerceAtLeast(1))
    layout((placeable.width * scale).roundToInt(), (placeable.height * scale).roundToInt()) {
        placeable.placeWithLayer(0, 0) {
            scaleX = scale
            scaleY = scale
            transformOrigin = TransformOrigin(0f, 0f)
        }
    }
}

/**
 * Zielauswahl bis zur fertigen Route (mit HERE + OSM-Anpassung einige Sekunden): Umschalter, Ziel, [status], Abbrechen.
 * Bleibt auch nach einem Fehlschlag stehen (Warten auf GPS, keine Verbindung), solange der Retry läuft.
 */
@Composable
fun RouteLoadingPanel(
    visible: Boolean,
    destinationName: String?,
    onCancel: () -> Unit,
    travelMode: TravelMode = TravelMode.CAR,
    onSelectMode: (TravelMode) -> Unit = {},
    status: String = RouteLoading.CALCULATING.text,
    modifier: Modifier = Modifier
) {
    val navigationBarHeight = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .routePanel(side = isLandscape())
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp + navigationBarHeight)
        ) {
            // Schon hier umschaltbar: wer Rad will, muss nicht erst die Auto-Route (HERE + OSM, einige Sekunden) abwarten
            ModeSwitcher(travelMode, onSelectMode)
            Spacer(modifier = Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = destinationName ?: "Ziel",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = status,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                OutlinedButton(
                    onClick = onCancel,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.size(56.dp)
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Routenberechnung abbrechen", modifier = Modifier.size(28.dp))
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun RoutePreviewContent(
    state: NavigationState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    selectedRouteIndex: Int = 0,
    onSelectRoute: (Int) -> Unit = {},
    travelMode: TravelMode = TravelMode.CAR,
    onSelectMode: (TravelMode) -> Unit = {}
) {
    val main = state.route ?: return
    val routes = listOf(main) + main.alternatives.map { it.route }
    val selected = selectedRouteIndex.coerceIn(routes.indices)
    val route = routes[selected]

    // Swipe-Offset State
    var offsetX by remember { mutableFloatStateOf(0f) }
    val swipeThreshold = 150f  // Pixel zum Auslösen des Abbrechens

    // ETA berechnen
    val eta = Calendar.getInstance().apply {
        add(Calendar.SECOND, route.duration.toInt())
    }
    val etaFormat = SimpleDateFormat("HH:mm", Locale.GERMANY)
    val etaString = etaFormat.format(eta.time)

    // Traffic delay
    val trafficDelay = if (route.hasTrafficData && route.typicalDuration != null) {
        (route.duration - route.typicalDuration).toInt()
    } else 0

    Column(
        modifier = Modifier
            .offset { IntOffset(offsetX.roundToInt(), 0) }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (kotlin.math.abs(offsetX) > swipeThreshold) {
                            onCancel()
                        }
                        offsetX = 0f
                    },
                    onDragCancel = {
                        offsetX = 0f
                    },
                    onHorizontalDrag = { _, dragAmount ->
                        offsetX += dragAmount
                    }
                )
            }
    ) {
        // Querformat: die Spalte ist niedrig — mit Alternativen lag „Navigation starten“ unter dem sichtbaren Bereich.
        // Darum scrollt nur der Teil über der Aktionszeile; im Hochformat bleibt alles wie es war.
        Column(if (isLandscape()) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier) {
            ModeSwitcher(travelMode, onSelectMode)
            Spacer(modifier = Modifier.height(12.dp))

            // Ziel
            Text(
                text = state.destinationName ?: "Ziel",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (state.approximateStart) Text(APPROX_START_HINT, fontSize = 13.sp, color = WarnColor)

            Spacer(modifier = Modifier.height(8.dp))

            // Route-Info mit ETA
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Distanz
                Column {
                    Text(
                        text = route.distance.formatDistance(),
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = route.duration.formatDuration(),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // ETA mit Verkehr-Delay neben der Zeit
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = etaString,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    // Verkehr als „inkl. N min Verkehr“, nicht „+N“ (verwechselbar mit Alternativ-Differenz)
                    trafficLabel(trafficDelay.toDouble())?.let {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = it, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (routes.size > 1) {
                Spacer(modifier = Modifier.height(12.dp))
                RouteCards(routes, selected, onSelectRoute)
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Start nach Alternativwahl (OSM-Anpassung läuft noch)
        if (state.isRecalculating) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        // Abbrechen sichtbar und groß genug fürs Auto (vorher nur per unsichtbarer Wischgeste)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = onCancel,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(56.dp)
            ) {
                Icon(Icons.Filled.Close, contentDescription = "Route abbrechen", modifier = Modifier.size(28.dp))
            }
            // Start-Button - Farben passen sich an Theme an
            Button(
                onClick = onStart,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface,
                    contentColor = MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).height(56.dp)
            ) {
                Text(text = "Navigation starten", fontSize = 18.sp)
            }
        }
    }
}

/** „inkl. 4 min Verkehr“, null bei < 1 min. */
private fun trafficLabel(delayS: Double): String? =
    Math.round(delayS / 60.0).takeIf { it > 0 }?.let { "inkl. $it min Verkehr" }

private fun Route.trafficDelayS(): Double =
    if (hasTrafficData && typicalDuration != null) (duration - typicalDuration).coerceAtLeast(0.0) else 0.0

/** Routenkarten der Vorschau (max. 3): Dauer, ETA, Distanz, „über …“, Verkehr. Tippen wählt. */
@Composable
private fun RouteCards(routes: List<Route>, selected: Int, onSelect: (Int) -> Unit) {
    val etaFormat = remember { SimpleDateFormat("HH:mm", Locale.GERMANY) }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        routes.forEachIndexed { i, r ->
            val isSel = i == selected
            val fg = if (isSel) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
            val via = RouteAlternatives.viaLabel(r, routes.filterIndexed { j, _ -> j != i })
            val eta = Calendar.getInstance().apply { add(Calendar.SECOND, r.duration.toInt()) }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isSel) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                    .clickable { onSelect(i) }
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(RouteAlternatives.durationLabel(r.duration), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = fg)
                Text("${etaFormat.format(eta.time)} · ${r.distance.formatDistance()}", fontSize = 12.sp, color = fg)
                if (via != null) Text("über $via", fontSize = 12.sp, color = fg, maxLines = 1)
                trafficLabel(r.trafficDelayS())?.let { Text(it, fontSize = 11.sp, color = fg.copy(alpha = 0.8f), maxLines = 1) }
            }
        }
    }
}

/** Umleitungs-Angebot: übernimmt nach Countdown automatisch, großer Button behält die alte Route. */
@Composable
private fun RerouteOfferCard(offer: RerouteOffer, onKeep: () -> Unit) {
    var secondsLeft by remember(offer) { mutableIntStateOf(((offer.deadlineMs - System.currentTimeMillis()) / 1000).toInt()) }
    LaunchedEffect(offer) {
        while (true) {
            secondsLeft = ((offer.deadlineMs - System.currentTimeMillis() + 999) / 1000).toInt().coerceAtLeast(0)
            delay(250)
        }
    }
    val green = Color(0xFF2E7D32)
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        val via = offer.label?.let { " über $it" } ?: ""
        Text(
            text = "Schnellere Route$via · −${Math.round(offer.savingS / 60.0)} min",
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "Wird in $secondsLeft s übernommen",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = onKeep,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
        ) {
            Text("Alte Route behalten ($secondsLeft)", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        // Countdown-Balken in Angebotsfarbe
        LinearProgressIndicator(
            progress = { (secondsLeft / (RouteAlternatives.OFFER_COUNTDOWN_MS / 1000f)).coerceIn(0f, 1f) },
            color = green,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
        )
    }
}

// Lane-Guidance Panel - Google-Style: Pfeile pro Spur, empfohlene dicker
@Composable
private fun LaneGuidancePanel(
    laneInfo: LaneInfo,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        laneInfo.lanes.forEachIndexed { index, lane ->
            LaneIndicator(
                lane = lane,
                modifier = Modifier.padding(horizontal = 1.dp)
            )
            // Dünne Trennlinie zwischen Spuren
            if (index < laneInfo.lanes.size - 1) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(40.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f))
                )
            }
        }
    }
}

// Google-Style Lane Indicator: Pfeile pro Spur, mehrere Richtungen möglich
@Composable
private fun LaneIndicator(
    lane: Lane,
    modifier: Modifier = Modifier
) {
    // Empfohlene Spur: größer, voll sichtbar
    // Andere Spuren: kleiner, transparent
    val baseIconSize = if (lane.isRecommended) 40.dp else 28.dp
    val iconAlpha = if (lane.isRecommended) 1f else 0.4f
    val iconColor = MaterialTheme.colorScheme.onSurface

    Box(
        modifier = modifier
            .width(48.dp)
            .height(56.dp),
        contentAlignment = Alignment.Center
    ) {
        // EIN Pfeilkörper pro Spur (gemeinsamer Schaft, weich abzweigende Äste), Geometrie: LaneArrowGeometry.
        // Alpha als Layer statt in der Farbe, sonst wären überlappende Strich-/Spitzenflächen dunkler.
        LaneArrow(
            directions = lane.directions,
            color = iconColor,
            modifier = Modifier.size(baseIconSize).alpha(iconAlpha)
                .semantics { contentDescription = lane.directions.joinToString("+") }
        )
    }
}

@Composable
private fun LaneArrow(directions: List<String>, color: Color, modifier: Modifier = Modifier) {
    val glyph = remember(directions) { LaneArrowGeometry.glyph(directions) }
    Canvas(modifier = modifier) {
        val k = size.minDimension / LaneArrowGeometry.GRID
        fun path(ops: List<LaneArrowGeometry.Op>) = Path().apply {
            ops.forEach {
                when (it) {
                    is LaneArrowGeometry.MoveTo -> moveTo(it.x * k, it.y * k)
                    is LaneArrowGeometry.LineTo -> lineTo(it.x * k, it.y * k)
                    is LaneArrowGeometry.CubicTo -> cubicTo(it.x1 * k, it.y1 * k, it.x2 * k, it.y2 * k, it.x * k, it.y * k)
                    LaneArrowGeometry.Close -> close()
                }
            }
        }
        drawPath(path(glyph.stroke), color, style = Stroke(glyph.strokeWidth * k, cap = StrokeCap.Butt, join = StrokeJoin.Round))
        drawPath(path(glyph.fill), color)
    }
}

// Hilfsfunktion für Richtungspfeile (Fallback)
private fun getTurnIconRes(step: RouteStep?): Int {
    if (step == null) return R.drawable.ic_turn_straight

    return when (step.maneuver.type) {
        "depart", "continue" -> R.drawable.ic_turn_straight
        "arrive" -> R.drawable.ic_destination_flag
        "turn" -> when (step.maneuver.modifier) {
            "left", "sharp left" -> R.drawable.ic_turn_left
            "right", "sharp right" -> R.drawable.ic_turn_right
            "slight left" -> R.drawable.ic_turn_slight_left
            "slight right" -> R.drawable.ic_turn_slight_right
            "uturn" -> R.drawable.ic_turn_uturn
            else -> R.drawable.ic_turn_straight
        }
        "fork" -> when (step.maneuver.modifier) {
            "left" -> R.drawable.ic_turn_slight_left
            "right" -> R.drawable.ic_turn_slight_right
            else -> R.drawable.ic_turn_straight
        }
        "off ramp", "on ramp", "merge" -> when (step.maneuver.modifier) {
            "left", "slight left", "sharp left" -> R.drawable.ic_turn_slight_left
            else -> R.drawable.ic_turn_slight_right
        }
        // Kreisverkehr: Fallback auf Icon wenn keine Exit-Nummer
        "roundabout", "rotary", "exit roundabout", "exit rotary" -> R.drawable.ic_roundabout
        else -> R.drawable.ic_turn_straight
    }
}

// Prüft ob ein Schritt ein Kreisverkehr-Manöver ist
private fun RouteStep?.isRoundabout(): Boolean {
    return this?.maneuver?.type in listOf("roundabout", "rotary", "exit roundabout", "exit rotary")
}

/**
 * Kreisverkehr-Piktogramm (Rechtsverkehr, Fahrt gegen den Uhrzeigersinn):
 * gedimmter Ring, Einfahrt unten, der tatsächlich gefahrene Ringabschnitt und die
 * Ausfahrt (mit Pfeilspitze) in voller Farbe.
 *
 * @param exitNumber Ausfahrt-Nr. (nur Fallback wenn kein Winkel vorliegt)
 * @param turnAngleDeg 0° = geradeaus, +90° = rechts, ±180° = wenden
 */
@Composable
private fun RoundaboutVisualization(
    exitNumber: Int,
    color: Color,
    modifier: Modifier = Modifier,
    turnAngleDeg: Float? = null
) {
    Canvas(modifier = modifier.size(64.dp)) {
        val cx = size.width / 2
        val cy = size.height * 0.44f
        val ring = 13.dp.toPx()
        val sw = 5.dp.toPx()
        val center = Offset(cx, cy)

        // Ausfahrtwinkel: 0° = oben, +90° = rechts (Uhrzeigersinn), 180° = Einfahrt/unten.
        // Fallback ohne Geometrie: grobe Näherung für 4-armigen Kreisverkehr.
        val exitAngle = if (turnAngleDeg != null) {
            (turnAngleDeg + 360f) % 360f
        } else {
            when (exitNumber) { 1 -> 90f; 2 -> 0f; 3 -> 270f; else -> 180f }
        }

        // Ring gedimmt
        drawCircle(color.copy(alpha = 0.35f), ring, center, style = Stroke(sw))

        // Gefahrener Abschnitt: von unten (180°) gegen den Uhrzeigersinn bis zur Ausfahrt.
        // Compose-Winkel: 0 = 3 Uhr, im Uhrzeigersinn -> unsere Winkel - 90.
        var sweep = (180f - exitAngle + 360f) % 360f
        if (sweep < 10f) sweep = 360f  // Wenden: ganzer Ring
        drawArc(
            color = color,
            startAngle = 90f,
            sweepAngle = -sweep,
            useCenter = false,
            topLeft = Offset(cx - ring, cy - ring),
            size = androidx.compose.ui.geometry.Size(ring * 2, ring * 2),
            style = Stroke(sw)
        )

        // Einfahrt
        drawLine(color, Offset(cx, size.height), Offset(cx, cy + ring), strokeWidth = sw)

        // Ausfahrt mit Pfeilspitze
        val rad = Math.toRadians(exitAngle.toDouble())
        val dx = sin(rad).toFloat()
        val dy = -cos(rad).toFloat()
        val headLen = 11.dp.toPx()
        val headHalf = 8.dp.toPx()
        val tipR = (minOf(cx, cy) - 1.dp.toPx()).coerceAtLeast(ring + headLen + 4.dp.toPx())
        val base = Offset(cx + dx * (tipR - headLen), cy + dy * (tipR - headLen))
        drawLine(color, Offset(cx + dx * ring, cy + dy * ring), base, strokeWidth = sw)
        val tip = Offset(cx + dx * tipR, cy + dy * tipR)
        val px = -dy
        val py = dx
        drawPath(
            Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(base.x + px * headHalf, base.y + py * headHalf)
                lineTo(base.x - px * headHalf, base.y - py * headHalf)
                close()
            },
            color
        )
    }
}
