package de.dalang.nav.ui.transit

import de.dalang.nav.navigation.LatLng
import de.dalang.nav.transit.TransitGuidance
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.ui.theme.MapColors
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Die Verbindung, wie die Karte sie während der Begleitung zeigt (MainActivity gibt das Ergebnis an MapView, das damit
 * [TransitMapLayers.show] aufruft):
 * - Führt gerade die Fußroute der Begleitung über den aktuellen Fußabschnitt ([walkGuided]), wird dessen Fußweg aus
 *   der Auskunft nicht gezeichnet: dieselbe Strecke läge sonst zweimal auf der Karte, gepunktet und durchgezogen, und
 *   meist nicht deckungsgleich (zwei Router). Auf der Luftlinie führt keine Fußroute — der Fußweg der Auskunft bleibt
 *   dann als einziger Anhalt für den Weg sichtbar ([walkGuided] = false).
 * - Passierte Zwischenhalte ([stopStates]) fallen weg: die Punkte auf der Linie zeigen, was noch kommt.
 * - Die Fußroute beginnt dort, wo man stand, als sie angefragt wurde — nicht am Halt. Nach einem Ausstieg schließt ein
 *   kurzer Verbinder (gestrichelt wie die Fußwege) den Halt an ihren Anfang [walkStart] an, damit Linie, Halt und
 *   Fußroute nicht lose nebeneinanderliegen. Nur bis [WALK_LINK_MAX_M]: eine unterwegs neu berechnete Route beginnt
 *   weit vom Halt, dorthin gehört kein Strich. Und nur an einem Halt: wer auf freier Strecke ausgestiegen ist (die
 *   Begleitung hängt dann einen Fußweg von dort an), steht schon am Beginn seiner Fußroute.
 */
// ponytail: passierte Halte verschwinden, statt blasser zu werden — MapView reicht nur die Verbindung an show() durch.
// Für „blasser“: MapView gibt die TransitGuidance mit, geoJson setzt daraus je Halt eine Eigenschaft für die Deckkraft.
fun mapItinerary(itinerary: TransitItinerary, guidance: TransitGuidance?, walkGuided: Boolean, walkStart: LatLng? = null): TransitItinerary {
    val g = guidance ?: return itinerary
    return itinerary.copy(legs = itinerary.legs.mapIndexed { i, l ->
        when {
            l.isTransit -> stopStates(l, i, g).let { st -> l.copy(intermediateStops = l.intermediateStops.filterIndexed { j, _ -> st[j + 1] != StopState.PASSED }) }
            i == g.legIndex && walkGuided -> l.copy(geometry = walkStart
                ?.takeIf { itinerary.legs.getOrNull(i - 1)?.isTransit == true && l.from.isStop && l.from.position.distanceTo(it) in WALK_LINK_MIN_M..WALK_LINK_MAX_M }
                ?.let { listOf(l.from.position, it) }.orEmpty())
            else -> l
        }
    })
}

/** Verbinder Halt → Beginn der Fußroute: kürzer lohnt nicht (liegt unter dem Punkt des Halts), länger wäre irreführend. */
const val WALK_LINK_MIN_M = 5.0
const val WALK_LINK_MAX_M = 150.0

/**
 * So weit darf die Linie von der Haltestellen-Koordinate entfernt sein, damit der Halt auf ihr gezeichnet wird: die
 * Koordinate meint Bahnsteig oder Mast, die Linie die Gleis- bzw. Fahrbahnachse — an großen Stationen liegen einige
 * Dutzend Meter dazwischen. Weiter weg ist die Geometrie zu grob (oder fehlt); dann bleibt die Koordinate.
 */
const val STOP_SNAP_M = 80.0

/** Nächster Punkt auf dem Linienzug [line] zu [p]; null ohne Linie. Rechnet in der lokalen Ebene um [p]. */
internal fun nearestOnLine(p: LatLng, line: List<LatLng>): LatLng? {
    if (line.isEmpty()) return null
    val kx = Math.cos(Math.toRadians(p.lat))
    var best = line[0]
    var bestD = Double.MAX_VALUE
    for (i in 0 until line.size - 1) {
        val ax = (line[i].lng - p.lng) * kx
        val ay = line[i].lat - p.lat
        val bx = (line[i + 1].lng - p.lng) * kx
        val by = line[i + 1].lat - p.lat
        val len2 = (bx - ax) * (bx - ax) + (by - ay) * (by - ay)
        val t = if (len2 > 0) (-(ax * (bx - ax) + ay * (by - ay)) / len2).coerceIn(0.0, 1.0) else 0.0
        val x = ax + (bx - ax) * t
        val y = ay + (by - ay) * t
        if (x * x + y * y < bestD) { bestD = x * x + y * y; best = LatLng(p.lat + y, p.lng + x / kx) }
    }
    return best
}

/** Wo der Halt an [position] auf der Karte sitzt: auf der Linie der Fahrt, wenn sie nah genug liegt ([STOP_SNAP_M]). */
internal fun stopOnLine(position: LatLng, line: List<LatLng>): LatLng =
    nearestOnLine(position, line)?.takeIf { it.distanceTo(position) <= STOP_SNAP_M } ?: position

/**
 * Kartendarstellung einer Verbindung für MapView (dort aufrufen, MapView selbst bleibt unverändert):
 * Fahrten in Linienfarbe mit weißer Kontur, Fußwege gestrichelt in Routenfarbe, Ein-/Um-/Ausstiege als Punkte,
 * Zwischenhalte als kleine Punkte.
 *
 * ```
 * mapLibreMap.getStyle { style -> TransitMapLayers.show(style, itinerary, isDarkTheme) }  // bzw. clear(style)
 * ```
 * Nach einem Stilwechsel (Tag/Nacht) erneut [show] aufrufen.
 */
object TransitMapLayers {
    const val SOURCE = "transit-source"
    const val CASING_LAYER = "transit-casing-layer"
    const val LINE_LAYER = "transit-line-layer"
    const val WALK_LAYER = "transit-walk-layer"
    const val STOP_LAYER = "transit-stop-layer"
    const val MINOR_LAYER = "transit-minor-layer"
    private val LAYERS = listOf(STOP_LAYER, MINOR_LAYER, WALK_LAYER, LINE_LAYER, CASING_LAYER)

    /**
     * GeoJSON-FeatureCollection: je Abschnitt ein LineString mit `kind` ("transit"|"walk"), `color` (#RRGGBB), `leg`;
     * dazu Punkte `kind`="stop" mit `name` und `color` an Ein- und Ausstiegen und `kind`="minor" mit `color` an den
     * Zwischenhalten (ohne Beschriftung). Die Halte sitzen auf der Linie ([stopOnLine]); wo die Haltestellen-Koordinate
     * — dort enden die Fußwege — sichtbar daneben liegt, verbindet sie ein kurzer Strich `kind`="walk" mit `link` (ohne
     * `leg`) mit dem Punkt auf der Linie.
     */
    fun geoJson(itinerary: TransitItinerary, isDark: Boolean): String {
        val features = JSONArray()
        val walkColor = String.format("#%06X", 0xFFFFFF and MapColors.routeColor(isDark))
        itinerary.legs.forEachIndexed { i, leg ->
            if (leg.geometry.size < 2) return@forEachIndexed
            val coords = JSONArray().apply { leg.geometry.forEach { put(JSONArray().put(it.lng).put(it.lat)) } }
            features.put(feature(JSONObject().put("type", "LineString").put("coordinates", coords), JSONObject()
                .put("kind", if (leg.isTransit) "transit" else "walk")
                .put("color", if (leg.isTransit) lineColorHex(leg) else walkColor)
                .put("leg", i)))
        }
        itinerary.transitLegs.forEach { leg ->
            fun point(p: LatLng) = JSONObject().put("type", "Point").put("coordinates", JSONArray().put(p.lng).put(p.lat))
            leg.intermediateStops.forEach { s ->
                features.put(feature(point(stopOnLine(s.position, leg.geometry)), JSONObject().put("kind", "minor").put("color", lineColorHex(leg))))
            }
            listOf(leg.from, leg.to).forEach { s ->
                val on = stopOnLine(s.position, leg.geometry)
                features.put(feature(point(on), JSONObject().put("kind", "stop").put("name", s.name).put("color", lineColorHex(leg))))
                if (on.distanceTo(s.position) >= WALK_LINK_MIN_M) features.put(feature(
                    JSONObject().put("type", "LineString").put("coordinates", JSONArray()
                        .put(JSONArray().put(s.position.lng).put(s.position.lat)).put(JSONArray().put(on.lng).put(on.lat))),
                    JSONObject().put("kind", "walk").put("color", walkColor).put("link", true)))
            }
        }
        return JSONObject().put("type", "FeatureCollection").put("features", features).toString()
    }

    private fun feature(geometry: JSONObject, props: JSONObject) =
        JSONObject().put("type", "Feature").put("geometry", geometry).put("properties", props)

    fun show(style: Style, itinerary: TransitItinerary, isDark: Boolean) {
        val json = geoJson(itinerary, isDark)
        val src = style.getSourceAs<GeoJsonSource>(SOURCE)
        if (src != null) { src.setGeoJson(json); return }
        style.addSource(GeoJsonSource(SOURCE, json))
        val kind = Expression.get("kind")
        val color = Expression.toColor(Expression.get("color"))
        style.addLayer(LineLayer(CASING_LAYER, SOURCE).withProperties(
            PropertyFactory.lineColor(android.graphics.Color.WHITE), PropertyFactory.lineWidth(9f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
        ).withFilter(Expression.eq(kind, "transit")))
        style.addLayer(LineLayer(LINE_LAYER, SOURCE).withProperties(
            PropertyFactory.lineColor(color), PropertyFactory.lineWidth(6f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
        ).withFilter(Expression.eq(kind, "transit")))
        // line-dasharray ist nicht datengetrieben → eigener Layer für Fußwege
        style.addLayer(LineLayer(WALK_LAYER, SOURCE).withProperties(
            PropertyFactory.lineColor(color), PropertyFactory.lineWidth(4f),
            PropertyFactory.lineDasharray(arrayOf(0.5f, 2f)), PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
        ).withFilter(Expression.eq(kind, "walk")))
        // Zwischenhalte: kleine Punkte in Linienfarbe mit hellem Rand, unter den Ein-/Ausstiegen
        style.addLayer(CircleLayer(MINOR_LAYER, SOURCE).withProperties(
            PropertyFactory.circleRadius(3.5f), PropertyFactory.circleColor(color),
            PropertyFactory.circleStrokeColor(android.graphics.Color.WHITE), PropertyFactory.circleStrokeWidth(1.5f)
        ).withFilter(Expression.eq(kind, "minor")))
        style.addLayer(CircleLayer(STOP_LAYER, SOURCE).withProperties(
            PropertyFactory.circleRadius(6f), PropertyFactory.circleColor(android.graphics.Color.WHITE),
            PropertyFactory.circleStrokeColor(color), PropertyFactory.circleStrokeWidth(3f)
        ).withFilter(Expression.eq(kind, "stop")))
    }

    fun clear(style: Style) {
        LAYERS.forEach { style.getLayer(it)?.let(style::removeLayer) }
        style.getSource(SOURCE)?.let(style::removeSource)
    }
}
