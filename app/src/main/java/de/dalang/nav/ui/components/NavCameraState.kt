package de.dalang.nav.ui.components

import de.dalang.nav.navigation.TravelMode

/**
 * Was Bedienelemente von der Karte verdecken, in px: oben die Statusleiste, unten das Panel, links die Panel-Spalte des
 * Querformats.
 */
/** Die Panels über der Karte. Ihre Größe wird je Art und Lage (Hoch-/Querformat) gemessen und gemerkt. */
enum class MapPanel { ROUTE_PREVIEW, DRIVE, LOADING, TRANSIT }

data class MapObstruction(val top: Int = 0, val bottom: Int = 0, val start: Int = 0) {
    companion object {
        /**
         * Was das sichtbare Panel [shown] verdeckt — nur aus der Messung genau dieser Panel-Art in dieser Lage
         * ([sizes]: Breite × Höhe in px je Art und Querformat ja/nein). Wechselt die Art (Vorschau → Fahrt) oder die
         * Lage, steht die neue Größe erst einen Bildaufbau später fest; bis dahin null, nicht das Maß des Vorgängers:
         * der Aufrufer schätzt dann ([estimated]). Das Fahr-Panel sitzt in jeder Lage unten, die übrigen im Querformat
         * als Spalte links.
         */
        fun ofShown(statusBarPx: Int, shown: MapPanel?, landscape: Boolean, sizes: Map<Pair<MapPanel, Boolean>, Pair<Int, Int>>): MapObstruction? {
            val (w, h) = sizes[(shown ?: return null) to landscape]?.takeIf { it.second > 0 } ?: return null
            return of(statusBarPx, w, h, side = landscape && shown != MapPanel.DRIVE)
        }

        /**
         * Schätzung, solange nichts gemessen ist: ÖPNV-Panel als Spalte von 360 dp (Querformat) bzw. [transitFraction]
         * der Höhe, Fahr-Panel etwa 84 dp (höchstens ein Drittel der Höhe), sonst nur die Statusleiste.
         */
        fun estimated(
            statusBarPx: Int, navBarPx: Int, safeStartPx: Int, viewH: Int, dpPx: Float,
            transit: Boolean, transitFraction: Float, landscape: Boolean, navigating: Boolean
        ): MapObstruction = when {
            transit && landscape -> MapObstruction(statusBarPx, 0, safeStartPx + (360 * dpPx).toInt())
            transit -> MapObstruction(statusBarPx, (viewH * transitFraction).toInt())
            navigating -> MapObstruction(statusBarPx, minOf((84 * dpPx).toInt() + navBarPx, viewH / 3))
            else -> MapObstruction(statusBarPx)
        }

        /**
         * Aus der gemessenen Größe des Panels ([panelW] × [panelH], px): es sitzt unten über die ganze Breite und verdeckt
         * seine Höhe, oder — [side], Querformat — als Spalte links und verdeckt seine Breite (samt Rand neben der Notch).
         */
        fun of(statusBarPx: Int, panelW: Int, panelH: Int, side: Boolean): MapObstruction =
            if (side) MapObstruction(statusBarPx, 0, panelW) else MapObstruction(statusBarPx, panelH)
    }

    /** Unterscheidet sich um mehr als [px] von [other]? (Ausschnitt neu einpassen lohnt erst dann.) */
    fun differsFrom(other: MapObstruction?, px: Int): Boolean =
        other == null || kotlin.math.abs(bottom - other.bottom) > px || kotlin.math.abs(start - other.start) > px
}

/**
 * Entscheidungslogik der Karten-Kamera (Fahransicht vs. freier Modus), ohne MapLibre-Abhängigkeit
 * und damit unit-testbar. Wird nur vom Main-Thread (Gesten-Listener + AndroidView-update) benutzt.
 *
 * Freier Modus: Eine Geste während der Navigation stoppt das Mitführen. Zurück geht es ohne Button,
 * sobald der Nutzer lange genug nichts tut oder das nächste Manöver naht.
 */
internal class NavCameraState {
    companion object {
        /** Ruhezeit bis zur Rückkehr: lang genug für einen Blick auf die Karte, kurz genug, dass man nicht minutenlang ohne Fahransicht fährt. */
        const val FREE_TIMEOUT_MS = 8_000L
        /** Stark herausgezoomt = Übersicht bewusst gewollt → etwas länger stehen lassen. */
        const val FREE_TIMEOUT_OVERVIEW_MS = 15_000L
        /** Unterhalb dieses Zooms gilt die Ansicht als Übersicht (≈ Stadt/Region statt Straße; Fahransicht liegt bei 14–18.5). */
        const val OVERVIEW_ZOOM = 12.0
        /** Eine Geste wird mindestens so lange respektiert, auch kurz vor dem Manöver — sonst wäre es wieder "zurückgeschmissen". */
        const val MIN_FREE_MS = 3_000L
        /** Manöver gilt als nah unter max(300 m, 20 s Fahrzeit): 300 m deckt die Stadt-/Landstraßen-Vorankündigungen
         *  (200/500 m) ab, 20 s geben bei hohem Tempo Zeit, sich nach der Rückkehr zu orientieren (130 km/h ≈ 720 m). */
        const val MANEUVER_MIN_M = 300.0
        const val MANEUVER_LOOKAHEAD_S = 20.0
        /** Unter ~7 km/h (Ampel, Stau) läuft kein Manöver weg — dann gilt nur der Timeout, Übersicht an der Ampel bleibt. */
        const val MOVING_MIN_MS = 2.0f
        /** Übergang in die Fahransicht (Navigationsstart, Rückkehr aus dem freien Modus). */
        const val SNAP_MS = 600
        /** Weiter als das: direkt springen (moveCamera) — eine Animation wäre nur ein langer Schwenk über die Karte. */
        const val JUMP_M = 10_000.0

        fun snapDurationMs(distanceM: Double): Int = if (distanceM > JUMP_M) 0 else SNAP_MS

        /**
         * Neigung der Fahransicht. Auto/Rad 50° (Blick die Strecke voraus) — nicht steiler: der Pfeil sitzt weit unten
         * ([DRIVE_MARKER_Y]), mit mehr Neigung reichte der obere Bildrand bis an den Horizont, und die Karte müsste ein
         * Vielfaches an Kacheln laden. Zu Fuß flacher — bei 5 km/h zählt die Umgebung rundum (Hauseingänge, Querungen),
         * nicht was in 300 m kommt.
         */
        fun tiltDeg(mode: TravelMode): Double = if (mode == TravelMode.WALK) 40.0 else 50.0

        /**
         * Zu Fuß fester Zoom (~150 m Kartenbreite am Handy): der Tempo-/Manöver-Zoom des Autos pendelte bei
         * Gehtempo nur zwischen 18 und 18,5. Rad nutzt den Auto-Zoom (15–25 km/h liegen in dessen Stadt-Stufen 17–18).
         */
        const val WALK_ZOOM = 18.0

        /**
         * Rand der Fahransicht (links, oben, rechts, unten; px) — bei JEDER Kamerabewegung mitgeben: eine Kamera ohne Rand
         * behält in MapLibre den letzten (NativeMapView: Rand null = unverändert). Der Ausschnitt der ÖPNV-Vorschau lässt
         * unten Platz für die Verbindungsliste; ohne eigenen Rand der Fußweg-Führung danach säße der Pfeil
         * zu weit oben.
         *
         * Zu Fuß sitzt der Pfeil mitten in der freien Karte (sie dreht um ihn, die Umgebung zählt rundum). Auto/Rad weit
         * unten ([DRIVE_MARKER_Y] der Bildhöhe): was hinter einem liegt, braucht man nicht, voraus soll viel Strecke ins
         * Bild. Reicht das Panel bis dorthin: [minAbovePanelPx] darüber, höchstens bis zur Mitte der freien Karte.
         */
        fun followPadding(viewW: Int, viewH: Int, o: MapObstruction, walk: Boolean, minAbovePanelPx: Int): DoubleArray {
            val free = (o.top + viewH - o.bottom) / 2.0
            val y = (if (walk) free else minOf(viewH * DRIVE_MARKER_Y, maxOf((viewH - o.bottom - minAbovePanelPx).toDouble(), free)))
                .coerceIn(0.0, viewH.toDouble())
            // oben/unten so viel Rand, dass die Mitte dazwischen bei y liegt
            return doubleArrayOf(o.start.coerceIn(0, viewW / 2).toDouble(), (2 * y - viewH).coerceAtLeast(0.0), 0.0, (viewH - 2 * y).coerceAtLeast(0.0))
        }

        /** Auto/Rad: Höhe des Pfeils in der Fahransicht als Anteil der Bildhöhe von oben. */
        const val DRIVE_MARKER_Y = 0.8

        /**
         * Rand (links, oben, rechts, unten; px), um einen Ausschnitt mit [marginPx] Luft in die freie Karte einzupassen;
         * null = dafür ist die Ansicht zu klein (noch nicht vermessen).
         */
        fun fitPadding(viewW: Int, viewH: Int, o: MapObstruction, marginPx: Int): IntArray? =
            intArrayOf(o.start + marginPx, o.top + marginPx, marginPx, o.bottom + marginPx)
                .takeIf { viewW - it[0] - it[2] >= 200 && viewH - it[1] - it[3] >= 200 }

        /** Debug-Knopf: Kantenlänge und Abstand zum Rand (dp); der Kompass-Knopf der Karte misst höchstens [COMPASS_DP]. */
        const val FAB_DP = 96
        const val FAB_MARGIN_DP = 12
        const val COMPASS_DP = 48

        /**
         * Debug-Knopf oben rechts statt in der Mitte des rechten Rands? Sobald das Panel unten bis an ihn heranreicht
         * (hohe Verbindungsliste, aufgeklappte Zeitleiste, Vorschläge der Neuplanung; Fahr-Panel im Querformat) — er läge
         * sonst auf dem Panel. Die Spalte links im Querformat berührt ihn nicht.
         */
        fun fabOnTop(viewH: Int, o: MapObstruction, dpPx: Float): Boolean =
            viewH - o.bottom < viewH / 2 + ((FAB_DP / 2 + FAB_MARGIN_DP) * dpPx).toInt()

        /**
         * Um so viel (px) rückt der Debug-Knopf oben rechts nach unten, wenn dort die Zwischenziel-Anzeige steht
         * ([waypointShown], [waypointPx] hoch; noch nicht gemessen: 68 dp): beide haben denselben Platz, und ein Tipp auf
         * die Anzeige darf nicht den Knopf treffen. Ohne Anzeige 0.
         */
        fun fabDropPx(waypointShown: Boolean, waypointPx: Int, dpPx: Float): Int =
            if (!waypointShown) 0 else (if (waypointPx > 0) waypointPx else (68 * dpPx).toInt()) + (8 * dpPx).toInt()

        /**
         * Kompass-Knopf der Karte (oben rechts): Rand oben und rechts in px. Normal unter der Statusleiste plus 96 dp —
         * darin liegen die Suchleiste (84 dp) bzw. die Zwischenziel-Anzeige (bis 68 dp) — am rechten Rand. Zwei Fälle, in
         * denen er dort auf dem Debug-Knopf läge, dann links neben diesen:
         * - der Debug-Knopf sitzt oben rechts ([fabOnTop], um [fabDropPx] nach unten gerückt): auf dessen Höhe;
         * - wenig Höhe (Querformat): der Debug-Knopf in der Mitte des rechten Rands reicht bis an den Kompass heran.
         */
        fun compassMargins(
            statusBarPx: Int, safeEndPx: Int, dpPx: Float, viewH: Int = Int.MAX_VALUE, fabOnTop: Boolean = false, fabDropPx: Int = 0
        ): Pair<Int, Int> {
            fun dp(v: Int) = (v * dpPx).toInt()
            val top = statusBarPx + dp(96)
            val beside = safeEndPx + dp(FAB_MARGIN_DP + FAB_DP + 8)
            return when {
                fabOnTop -> statusBarPx + fabDropPx + dp(FAB_MARGIN_DP + (FAB_DP - COMPASS_DP) / 2) to beside
                top + dp(COMPASS_DP + 8) > viewH / 2 - dp(FAB_DP / 2) -> top to beside
                else -> top to safeEndPx + dp(16)
            }
        }

        fun shouldResume(idleMs: Long, zoom: Double, distanceToManeuverM: Double, speedMs: Float): Boolean {
            val maneuverNear = speedMs >= MOVING_MIN_MS &&
                distanceToManeuverM < maxOf(MANEUVER_MIN_M, MANEUVER_LOOKAHEAD_S * speedMs)
            if (idleMs >= MIN_FREE_MS && maneuverNear) return true
            return idleMs >= if (zoom < OVERVIEW_ZOOM) FREE_TIMEOUT_OVERVIEW_MS else FREE_TIMEOUT_MS
        }
    }

    /** Zeitpunkt der letzten Nutzer-Interaktion im freien Modus; 0 = Fahransicht führt. */
    var lastGestureAtMs = 0L
        private set
    /** Nach "Ziel erreicht" weiter mitfahren (Parkplatzsuche), bis der Nutzer die Karte bewegt. */
    var followAfterNav = false
        private set
    /** Nächster Follow-Schritt soll ein kurzer Übergang sein (statt der 1-s-Folge-Animation). */
    var snapPending = false
    /** Bis dahin läuft ein Übergang — keine Folge-Animation drüberlegen (würde ihn neu starten und bremsen). */
    var snapUntilMs = 0L

    private var wasNavigating = false

    val isFree get() = lastGestureAtMs > 0L

    /** OnCameraMoveStarted mit REASON_API_GESTURE. */
    fun onGesture(nowMs: Long) {
        followAfterNav = false
        if (wasNavigating) {
            lastGestureAtMs = nowMs
            snapPending = false
            snapUntilMs = 0L
        }
    }

    /** Kamera bewegt sich (im freien Modus nur durch Finger/Fling) → Timer läuft erst ab Ende der Geste. */
    fun onCameraMove(nowMs: Long) {
        if (isFree) lastGestureAtMs = nowMs
    }

    fun onUpdate(isNavigating: Boolean, hasRoute: Boolean) {
        if (wasNavigating != isNavigating) {
            lastGestureAtMs = 0L
            snapPending = isNavigating
            if (!isNavigating) followAfterNav = true
            wasNavigating = isNavigating
        }
        if (isNavigating || hasRoute) followAfterNav = false
    }

    /** Soll die Fahransicht jetzt führen? Beendet den freien Modus, wenn die Rückkehr-Regel greift. */
    fun follow(nowMs: Long, zoom: Double, distanceToManeuverM: Double, speedMs: Float): Boolean {
        if (!isFree) return true
        if (!shouldResume(nowMs - lastGestureAtMs, zoom, distanceToManeuverM, speedMs)) return false
        lastGestureAtMs = 0L
        snapPending = true
        return true
    }
}
