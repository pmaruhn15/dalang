package de.dalang.nav.ui.components

import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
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
        Column(
            modifier = Modifier
                .routePanel(side = isLandscape() && !state.isNavigating, scroll = false)  // die Vorschau scrollt in sich
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp + navigationBarHeight)
        ) {
            if (state.isNavigating) {
                if (rerouteOffer != null) RerouteOfferCard(rerouteOffer, onKeepRoute)
                // Aktive Navigation
                ActiveNavigationContent(
                    state = state,
                    onStop = onStopNavigation,
                    onMcDonaldsClick = onMcDonaldsClick,
                    onGasStationClick = onGasStationClick,
                    isMcDonaldsLoading = isMcDonaldsLoading,
                    travelMode = travelMode
                )
            } else {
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
}

@Composable
private fun isLandscape() = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

/**
 * Wo Vorschau und Ladeanzeige sitzen. Hochformat: unten über die ganze Breite. Querformat: als schmale Spalte unten
 * links — über die volle Breite deckte die Vorschau (mit Umschalter noch höher) die Karte fast ganz zu, und der
 * Debug-Button rechts lag auf den Routenkarten. Das Fahr-Panel bleibt in beiden Lagen unten über die ganze Breite.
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
 * ([ActiveNavigationContent]). Querformat: schmale Karte oben links, die Höhe gehört dort der Karte.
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

@Composable
private fun ActiveNavigationContent(
    state: NavigationState,
    onStop: () -> Unit,
    onMcDonaldsClick: () -> Unit,
    onGasStationClick: () -> Unit,
    isMcDonaldsLoading: Boolean = false,
    travelMode: TravelMode = TravelMode.CAR
) {
    // Panel ausgeklappt State - standardmäßig eingeklappt
    var isExpanded by remember { mutableStateOf(false) }

    // Auto-Hide nach 5 Sekunden
    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            delay(5000L)
            isExpanded = false
        }
    }

    // Klickbarer Bereich für Expand/Collapse
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() }
            ) {
                isExpanded = !isExpanded
            }
    ) {
        // Ankunftszeit links, Reststrecke und -zeit rechts; das Manöver steht oben ([ManeuverBanner])
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val etaFormat = remember { SimpleDateFormat("HH:mm", Locale.GERMANY) }
            val etaString = remember(state.totalTimeRemaining) {
                val eta = Calendar.getInstance().apply {
                    add(Calendar.SECOND, state.totalTimeRemaining.toInt())
                }
                etaFormat.format(eta.time)
            }
            Text(
                text = etaString,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            // Mindestabstand, der Rest des Platzes dehnt sich
            Spacer(modifier = Modifier.width(12.dp))
            Spacer(modifier = Modifier.weight(1f))
            // Rad/Fuß: Modus sichtbar (Auto bleibt wie bisher ohne Symbol)
            if (travelMode != TravelMode.CAR) {
                Icon(travelMode.icon, contentDescription = travelMode.label, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = "${state.totalDistanceRemaining.formatDistance()} • ${RouteAlternatives.durationLabel(state.totalTimeRemaining)}",
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false
            )
        }

        // Ausklappbarer Bereich mit Buttons
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column {
                Spacer(modifier = Modifier.height(16.dp))

                // POI-Buttons Zeile (Tankstelle/Drive-in als Zwischenziel: nur Auto)
                if (travelMode == TravelMode.CAR) Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    val buttonBg = MaterialTheme.colorScheme.onSurface
                    val buttonFg = MaterialTheme.colorScheme.surface

                    // McDonald's Button
                    Button(
                        onClick = {
                            onMcDonaldsClick()
                            isExpanded = false
                        },
                        enabled = !isMcDonaldsLoading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = buttonBg,
                            contentColor = buttonFg
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isMcDonaldsLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = buttonFg,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Image(
                                painter = painterResource(id = R.drawable.ic_mcdonalds),
                                contentDescription = "McDonald's",
                                modifier = Modifier.size(24.dp),
                                colorFilter = ColorFilter.tint(buttonFg)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("McDonald's")
                        }
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    // Tankstelle Button
                    Button(
                        onClick = {
                            onGasStationClick()
                            isExpanded = false
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = buttonBg,
                            contentColor = buttonFg
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_gas_station),
                            contentDescription = "Tankstelle",
                            modifier = Modifier.size(24.dp),
                            colorFilter = ColorFilter.tint(buttonFg)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Tankstelle")
                    }
                }

                if (travelMode == TravelMode.CAR) Spacer(modifier = Modifier.height(12.dp))

                // Stop-Button
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Navigation beenden",
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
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
