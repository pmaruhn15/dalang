package de.dalang.nav.navigation

enum class WaypointType {
    MCDONALDS,
    GAS_STATION
}

data class NavigationState(
    val isNavigating: Boolean = false,
    val route: Route? = null,
    val currentStepIndex: Int = 0,
    val distanceToNextStep: Double = 0.0,
    val totalDistanceRemaining: Double = 0.0,
    val totalTimeRemaining: Double = 0.0,
    val currentLocation: LatLng? = null,
    val destination: LatLng? = null,
    val destinationName: String? = null,
    val isRecalculating: Boolean = false,
    /** Vorschau ohne frischen Fix ab der letzten bekannten Position berechnet: die Vorschau sagt es dazu. */
    val approximateStart: Boolean = false,
    /** Auf der Route, aber falsch herum (RouteProgress.wrongWay): Panel zeigt "Bitte wenden". */
    val wrongWay: Boolean = false,
    /** Off-Route erkannt, Neuberechnung läuft/steht an: kein Manöver der alten Route zeigen. */
    val offRoute: Boolean = false,
    val hasArrived: Boolean = false,
    // Waypoint (Zwischenziel) - z.B. McDonald's oder Tankstelle
    val waypoint: LatLng? = null,
    val waypointName: String? = null,
    val waypointType: WaypointType? = null,
    val distanceToWaypoint: Double = 0.0,
    val timeToWaypoint: Double = 0.0
) {
    val currentStep: RouteStep?
        get() = route?.steps?.getOrNull(currentStepIndex)

    val nextStep: RouteStep?
        get() = route?.steps?.getOrNull(currentStepIndex + 1)

    /**
     * Findet das nächste relevante Manöver (überspringt "Geradeaus" etc.)
     * Gibt den Index des Steps zurück oder null wenn keins gefunden.
     *
     * Why: step.maneuver.location liegt am ANFANG des Steps. currentStepIndex
     * zeigt auf den Step durch dessen Geometrie wir gerade fahren — sein
     * Manöver liegt also hinter uns. Das nächste anstehende Manöver beginnt
     * bei currentStepIndex + 1.
     */
    fun findNextRelevantStepIndex(): Int? {
        val steps = route?.steps ?: return null
        for (i in (currentStepIndex + 1) until steps.size) {
            // Innere arrive/depart einer Route mit Zwischenziel nicht als Manöver anzeigen
            val inner = i < steps.lastIndex && steps[i].maneuver.type in setOf("arrive", "depart")
            if (steps[i].isRelevantManeuver() && !inner) {
                return i
            }
        }
        return null
    }

    /**
     * Gibt das nächste relevante Manöver zurück (überspringt "Geradeaus" etc.)
     */
    val nextRelevantStep: RouteStep?
        get() {
            val index = findNextRelevantStepIndex() ?: return null
            return route?.steps?.getOrNull(index)
        }

    /**
     * Distanz zum nächsten relevanten Manöver.
     *
     * distanceToNextStep enthält die Distanz zum Anfang von Step (currentStepIndex + 1)
     * — also zum direkt nächsten Manöver. Liegt das nächste relevante Manöver
     * weiter hinten, addiere die Längen der dazwischenliegenden Steps.
     */
    fun distanceToNextRelevantStep(): Double {
        val steps = route?.steps ?: return distanceToNextStep
        val relevantIndex = findNextRelevantStepIndex() ?: return distanceToNextStep

        // Direkt nächstes Manöver ist relevant — distanceToNextStep ist schon dorthin gemessen.
        if (relevantIndex == currentStepIndex + 1) {
            return distanceToNextStep
        }

        // Sonst: Distanz zum nächsten Manöver + Längen der Steps dazwischen.
        var totalDistance = distanceToNextStep
        for (i in (currentStepIndex + 1) until relevantIndex) {
            totalDistance += steps.getOrNull(i)?.distance ?: 0.0
        }
        return totalDistance
    }

    /**
     * Liefert den realen Drehwinkel im Kreisverkehr in Grad relativ zur Anfahrtsrichtung.
     *
     * 0° = geradeaus durch, +90° = rechts ab, -90° = links ab, ±180° = wenden.
     *
     * Why: Der bisherige Code nahm starre 90°-Quadranten an (Exit 1=rechts, 2=oben, ...),
     * was bei 3-/5-/6-Exit-Kreisverkehren oder schiefer Geometrie immer falsch war.
     * Stattdessen leiten wir die Drehung aus den Bearings der angrenzenden Step-Geometrien ab.
     *
     * Returns null wenn nicht genug Geometrie da ist oder kein Roundabout-Step ansteht.
     */
    fun computeRoundaboutTurnAngleDeg(): Float? {
        val steps = route?.steps ?: return null
        val nextIdx = findNextRelevantStepIndex() ?: return null
        val displayStep = steps.getOrNull(nextIdx) ?: return null
        if (!displayStep.isRoundaboutType()) return null

        val prevStep = steps.getOrNull(nextIdx - 1)
        val afterStep = steps.getOrNull(nextIdx + 1)

        // Anfahrt: bevorzugt das Ende des vorigen Steps, sonst der Anfang dieses Steps.
        val entryGeom = prevStep?.geometry?.takeLast(2)?.takeIf { it.size >= 2 }
            ?: displayStep.geometry.take(2).takeIf { it.size >= 2 }
            ?: return null
        // Wegfahrt: bevorzugt der Anfang des nächsten Steps, sonst das Ende dieses Steps.
        val exitGeom = afterStep?.geometry?.take(2)?.takeIf { it.size >= 2 }
            ?: displayStep.geometry.takeLast(2).takeIf { it.size >= 2 }
            ?: return null

        val bearingIn = bearingDeg(entryGeom[0], entryGeom[1])
        val bearingOut = bearingDeg(exitGeom[0], exitGeom[1])
        var diff = bearingOut - bearingIn
        while (diff > 180) diff -= 360
        while (diff < -180) diff += 360
        return diff.toFloat()
    }
}

private fun RouteStep.isRoundaboutType(): Boolean {
    return maneuver.type in setOf("roundabout", "rotary", "exit roundabout", "exit rotary")
}

private fun bearingDeg(from: LatLng, to: LatLng): Double {
    val lat1 = Math.toRadians(from.lat)
    val lat2 = Math.toRadians(to.lat)
    val dLng = Math.toRadians(to.lng - from.lng)
    val y = Math.sin(dLng) * Math.cos(lat2)
    val x = Math.cos(lat1) * Math.sin(lat2) - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLng)
    return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0
}

sealed class NavigationEvent {
    data class Instruction(val text: String) : NavigationEvent()
    data class StepChanged(val step: RouteStep) : NavigationEvent()
    object Recalculating : NavigationEvent()
    object Arrived : NavigationEvent()
}

/**
 * Prüft ob dieser Schritt ein relevantes Manöver ist, das angesagt werden soll.
 * "Geradeaus fahren" und ähnliche werden übersprungen.
 */
fun RouteStep.isRelevantManeuver(): Boolean {
    return when (maneuver.type) {
        // Relevante Manöver (werden angesagt)
        "turn", "roundabout", "rotary", "exit roundabout", "exit rotary",
        "fork", "merge", "on ramp", "off ramp", "arrive", "depart" -> true

        // Nicht relevante Manöver (werden übersprungen)
        "continue", "new name", "notification" -> false

        // Unbekannte Typen: nur ansagen wenn sie eine Richtung haben
        else -> maneuver.modifier != null && maneuver.modifier != "straight"
    }
}

/**
 * Voransage-Distanzen (m) nach Straßentyp des Abschnitts, auf dem man auf das Manöver
 * zufährt (= aktueller Step) — NICHT nach eigenem Tempo, sonst gilt im Autobahnstau
 * das Stadt-Schema. Autobahn: OSM highway=motorway (über OSRM-classes) oder, für
 * Schnellstraßen/unbekannt, geplanter Schnitt >= 85 km/h aus dem Routing.
 * Die erste (größte) Distanz ist auch der Punkt, ab dem die Spuranzeige erscheint.
 */
fun announceDistancesM(roadStep: RouteStep?): List<Int> = when {
    isFastRoad(roadStep) -> listOf(5000, 1000, 300)  // Fernankündigung, Vorbereitung, kurz davor
    plannedKmh(roadStep) >= 55 -> listOf(500, 100)   // Landstraße
    else -> listOf(200, 50)                           // Stadt: vorbereiten + jetzt
}

/**
 * Ab welcher Entfernung die Spuren des nächsten Manövers [next] gezeigt werden: mit der ersten Voransage der Straße,
 * auf der man fährt ([current]). Auf einer Auf- oder Abfahrt und vor einer solchen aber mindestens [LANES_AT_RAMP_M]
 * vorher: auf der Rampe gälte sonst die kurze Stadt-Schwelle, und die Spurwahl käme erst hinter der Verzweigung.
 */
fun lanesShownFromM(current: RouteStep?, next: RouteStep?): Int {
    val first = announceDistancesM(current).first()
    return if (current?.maneuver?.type in RAMP_TYPES || next?.maneuver?.type in RAMP_TYPES) maxOf(first, LANES_AT_RAMP_M) else first
}
const val LANES_AT_RAMP_M = 1000
private val RAMP_TYPES = setOf("on ramp", "off ramp")

/**
 * Voransage-Schwellen für Manöver [r] von [steps]. Vor dem Ziel keine unter [ARRIVE_ANNOUNCE_MIN_M]: dort kommt gleich
 * "Ziel erreicht" (Ankunft ab < 100 m Restroute) — sonst käme die Voransage unmittelbar vor "Ziel erreicht".
 */
fun announceDistancesFor(steps: List<RouteStep>, r: Int, guidance: Guidance = Guidance.CAR): List<Int> {
    val th = guidance.announceM ?: announceDistancesM(steps.getOrNull(r - 1))
    return if (r == steps.lastIndex && steps[r].maneuver.type == "arrive") th.filter { it > ARRIVE_ANNOUNCE_MIN_M } else th
}
const val ARRIVE_ANNOUNCE_MIN_M = 100

/** arrive/depart mitten in der Route = Zwischenziel-Naht der kombinierten Waypoint-Route. */
fun isInnerStop(steps: List<RouteStep>, i: Int): Boolean {
    val type = steps[i].maneuver.type
    return (type == "arrive" && i < steps.size - 1) || (type == "depart" && i > 0)
}

/** Fällige Voransage: [text] für Manöver [step] (Index) in [distanceM]; [then] = mit angesagte Folgemanöver. */
class Announcement(val text: String, val step: Int, val distanceM: Double, val then: List<Int> = emptyList())

/**
 * Distanz-Voransage für das nächste relevante Manöver nach [stepIndex], gemessen entlang der Route ([distanceToStep]).
 * Kein Distanz-Fenster (bei 120 km/h springt GPS 33 m/s weit drüber), sondern "Schwelle unterschritten und noch nicht
 * angesagt" ([consumeAnnouncements]); Auto: Schwellen nach Straßentyp des Steps, auf dem man zufährt.
 * Rad/Fuß: dicht folgende Manöver ([chainedManeuvers]) kommen mit der letzten Ansage mit ("Gleich …, dann …") und
 * werden nicht nochmal einzeln angesagt; ist die Folge länger, kommt der Rest als "Danach …", sobald das erste
 * passiert ist. Verbrauchte Schwellen landen in [announced] (Manöver-Ort, Schwelle).
 * null = nichts fällig.
 */
fun dueAnnouncement(
    steps: List<RouteStep>, stepIndex: Int, distanceToStep: (Int) -> Double,
    announced: MutableSet<Pair<LatLng, Int>>, guidance: Guidance = Guidance.CAR
): Announcement? {
    val r = (stepIndex + 1 until steps.size).firstOrNull { steps[it].isRelevantManeuver() && !isInnerStop(steps, it) } ?: return null
    val step = steps[r]
    val d = distanceToStep(r)
    val thresholds = announceDistancesFor(steps, r, guidance)
    val key = step.maneuver.location
    val consume = consumeAnnouncements(d, thresholds, thresholds.filter { (key to it) in announced }.toSet())
    /** Folgemanöver als angesagt merken; true = war noch offen. */
    fun mark(c: Int) = announceDistancesFor(steps, c, guidance).map { announced.add(steps[c].maneuver.location to it) }.any { it }
    if (consume.isEmpty()) {
        // r ist fertig angesagt (als "…, dann r"). Geht die dichte Folge dahinter weiter (mehr als drei Manöver am
        // Stück), die nächsten jetzt nachschieben — nach dem Passieren von r käme ihre Ansage zu spät.
        if (thresholds.isEmpty() || thresholds.any { (key to it) !in announced }) return null
        val more = chainedManeuvers(steps, r, guidance).filter { mark(it) }
        if (more.isEmpty()) return null
        val text = "Danach " + more.joinToString(", dann ") { steps[it].toGermanInstruction().replaceFirstChar { c -> c.lowercase() } }
        return Announcement(text, more.first(), distanceToStep(more.first()), more.drop(1))
    }
    consume.forEach { announced.add(key to it) }
    val then = if (thresholds.min() in consume) chainedManeuvers(steps, r, guidance).onEach { mark(it) } else emptyList()
    return Announcement(announcementText(d, step, guidance, then.map { steps[it] }), r, d, then)
}

/**
 * Rad/Fuß: Manöver, die so dicht auf Manöver [r] folgen (je < [Guidance.chainStepsBelowM]: Rad 50 m ≈ 9 s,
 * Fuß 30 m), dass ihre eigene Ansage erst nach dem Passieren des vorigen und damit zu spät käme — bei 10–20 m
 * Lagefehler um Ecken oft gar nicht mehr. Sie werden mit der letzten Ansage von [r] mit angesagt, höchstens zwei
 * ("Gleich links abbiegen, dann rechts abbiegen, dann links halten"). Auto: nie.
 */
fun chainedManeuvers(steps: List<RouteStep>, r: Int, guidance: Guidance): List<Int> {
    val limit = guidance.chainStepsBelowM
    val chain = ArrayList<Int>(2)
    var gap = 0.0
    for (next in r + 1 until steps.size) {
        gap += steps[next - 1].distance
        if (gap >= limit) break
        if (!steps[next].isRelevantManeuver()) continue
        if (steps[next].maneuver.type in setOf("arrive", "depart")) break
        chain += next
        if (chain.size == 2) break
        gap = 0.0
    }
    return chain
}

/**
 * Text der Voransage [distanceM] vor [step]. Auto: auf 50 m bzw. 0,5 km gerundet. Rad/Fuß ([Guidance.announceM]):
 * unter 100 m auf 10 m, und sobald die kleinste Schwelle mitverbraucht ist ([consumeAnnouncements]) "Gleich …" —
 * "In 10 Metern" wäre bei 5–10 m GPS-Fehler eine Scheingenauigkeit. [then]: dicht folgende Manöver ([chainedManeuvers]).
 */
fun announcementText(distanceM: Double, step: RouteStep, guidance: Guidance = Guidance.CAR, then: List<RouteStep> = emptyList()): String {
    val instruction = step.toGermanInstruction()
    val slow = guidance.announceM
    if (slow != null && distanceM < slow.min() * 1.5) {
        return "Gleich " + (listOf(step) + then).joinToString(", dann ") { it.toGermanInstruction().replaceFirstChar { c -> c.lowercase() } }
    }
    val dist = if (distanceM >= 950) {
        val km = Math.round(distanceM / 500.0) * 0.5  // auf 0,5 km
        if (km % 1.0 == 0.0) "${km.toInt()} Kilometern" else "${km.toString().replace('.', ',')} Kilometern"
    } else if (slow != null && distanceM < 95) {
        "${Math.round(distanceM / 10.0) * 10} Metern"
    } else {
        "${(Math.round(distanceM / 50.0) * 50).coerceAtLeast(50)} Metern"
    }
    return "In $dist: $instruction"
}

/**
 * Ziel erreicht: Routenende entlang des Wegs ([RouteProgress.atRouteEnd]), oder Zielpunkt (liegt oft neben dem Weg)
 * nah UND Restroute kurz. [toDestM] = Luftlinie zum Ziel.
 */
fun hasArrived(p: RouteProgress, toDestM: Double, guidance: Guidance = Guidance.CAR): Boolean =
    p.atRouteEnd || p.matched && toDestM < guidance.arrivalRadiusDestM && p.remainingM < guidance.arrivalMaxRemainingM

/** Autobahn (OSM motorway) oder Schnellstraße (geplant >= 85 km/h). */
fun isFastRoad(roadStep: RouteStep?): Boolean = roadStep?.isMotorway == true || plannedKmh(roadStep) >= 85

// Straßentyp aus der verkehrsfreien Dauer: die HERE-Gesamtdauer wird global auf die Steps
// skaliert, Stau irgendwo würde sonst eine freie Autobahn zur "Landstraße" machen.
private fun plannedKmh(roadStep: RouteStep?): Double {
    val dur = roadStep?.freeFlowDuration ?: roadStep?.duration ?: 0.0
    return if (roadStep != null && dur > 0) roadStep.distance / dur * 3.6 else 0.0
}

fun RouteStep.toGermanInstruction(): String {
    val directionText = when (maneuver.type) {
        "depart" -> "Los geht's"
        "arrive" -> "Ziel erreicht"
        "turn" -> when (maneuver.modifier) {
            "left" -> "Links abbiegen"
            "right" -> "Rechts abbiegen"
            "slight left" -> "Leicht links halten"
            "slight right" -> "Leicht rechts halten"
            "sharp left" -> "Scharf links abbiegen"
            "sharp right" -> "Scharf rechts abbiegen"
            "uturn" -> "Bitte wenden"
            else -> "Abbiegen"
        }
        "continue" -> "Weiter geradeaus"
        "merge" -> "Einfädeln"
        "on ramp", "off ramp" -> "Ausfahrt nehmen"
        "fork" -> when (maneuver.modifier) {
            "left" -> "Links halten"
            "right" -> "Rechts halten"
            else -> "Gabelung"
        }
        "roundabout", "rotary" -> "Im Kreisverkehr"
        "exit roundabout", "exit rotary" -> "Kreisverkehr verlassen"
        "new name" -> "Weiter auf der Straße"
        else -> "Weiter"
    }

    // Nur deutsche Straßennamen anhängen (keine englischen OSRM/HERE Instruktionen)
    // Ein Name gilt als deutsch wenn er keine typischen englischen Phrasen enthält
    val streetName = instruction.takeIf { name ->
        name.isNotBlank() &&
        !name.contains("go ", ignoreCase = true) &&
        !name.contains("turn ", ignoreCase = true) &&
        !name.contains("continue ", ignoreCase = true) &&
        !name.contains("head ", ignoreCase = true) &&
        !name.contains(" for ", ignoreCase = true) &&
        !name.contains(" on ", ignoreCase = true) &&
        !name.contains(" onto ", ignoreCase = true) &&
        !name.matches(Regex(".*\\d+\\s*(m|km|meters|kilometers).*", RegexOption.IGNORE_CASE))
    }

    return if (streetName != null) {
        "$directionText auf $streetName"
    } else {
        directionText
    }
}

/**
 * Distanz für die Anzeige (Panel, Benachrichtigung) — die eine Stelle dafür, in allen Modi. Gerundet, nicht abgeschnitten.
 * - unter 100 m auf 10 m (mindestens „10 m“) — feiner als die Ansage des Autos, die dort bei 50 m bleibt: kurz vor dem
 *   Manöver soll die Zahl sichtbar herunterzählen;
 * - bis unter 950 m auf 50 m, wie die Ansage ([announcementText]);
 * - ab 950 m in Kilometern wie die Ansage, aber auf 0,1 km (die Ansage rundet auf halbe Kilometer), ab 10 km ganze.
 * Die Stufen schließen aneinander an (… 90 m, 100 m, 150 m … 900 m, 1,0 km …): beim Herunterzählen wird die Zahl nie
 * wieder größer.
 */
fun Double.formatDistance(): String {
    val m = when {
        this < 95 -> Math.round(this / 10) * 10
        this < 950 -> Math.round(this / 50) * 50
        else -> Math.round(this / 100) * 100
    }
    return when {
        m >= 9950 -> "${Math.round(this / 1000)} km"
        m >= 1000 -> String.format("%.1f km", m / 1000.0)
        else -> "${maxOf(m, 10L)} m"
    }
}

/** Gerundet wie [RouteAlternatives.durationLabel], damit Panel und Vorschau dieselbe Minute zeigen. */
fun Double.formatDuration(): String {
    val minutes = Math.round(this / 60).toInt()
    val hours = minutes / 60
    val remainingMinutes = minutes % 60

    return if (hours > 0) {
        "$hours Std. $remainingMinutes Min."
    } else {
        "$minutes Min."
    }
}
