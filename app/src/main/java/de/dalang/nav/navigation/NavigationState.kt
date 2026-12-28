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
        if (km == 1.0) "einem Kilometer" else if (km % 1.0 == 0.0) "${km.toInt()} Kilometern" else "${km.toString().replace('.', ',')} Kilometern"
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

/** Dank nach „Ziel erreicht“: englischer Satz in deutscher Schreibweise, damit die deutsche Stimme ihn mit hörbarem Akzent spricht. */
const val ARRIVAL_THANKS = "Senk ju for träwelling wis Da Lang."

/** Ruf zum Fahrtbeginn; so geschrieben, wie ihn die deutsche Stimme sprechen soll. Die Sprachausgabe ruft ihn, statt ihn zu sprechen. */
const val START_CALL = "Lets facking go!"

/** Uhrzeit, wie sie gesprochen wird: „14 Uhr 5“, zur vollen Stunde „14 Uhr“. */
fun spokenTime(hour: Int, minute: Int): String = "$hour Uhr" + if (minute > 0) " $minute" else ""

/** Ansage zum Fahrtbeginn: wohin es geht, wann man ankommt ([arrival], gesprochene Uhrzeit), zuletzt der Ruf. */
fun startAnnouncement(destinationName: String?, arrival: String): String =
    (destinationName?.takeIf { it.isNotBlank() }?.let { "Ziel: $it. " } ?: "") + "Ankunft um $arrival. $START_CALL"

/** Eine Ansage als gesprochener Teil und der Ruf zum Fahrtbeginn an ihrem Ende (null = sie endet nicht mit ihm). */
fun splitStartCall(text: String): Pair<String, String?> =
    if (text.endsWith(START_CALL)) text.removeSuffix(START_CALL).trim() to START_CALL else text to null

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
        "roundabout", "rotary" -> maneuver.exit?.let { "Im Kreisverkehr die ${exitPhrase(it)} nehmen" } ?: "Im Kreisverkehr"
        "exit roundabout", "exit rotary" -> maneuver.exit?.let { "Kreisverkehr an der ${exitPhrase(it, dative = true)} verlassen" } ?: "Kreisverkehr verlassen"
        "new name" -> "Weiter auf der Straße"
        else -> "Weiter"
    }

    return streetName()?.let { "$directionText auf $it" } ?: directionText
}

private val EXIT_ORDINALS = listOf("erste", "zweite", "dritte", "vierte", "fünfte", "sechste", "siebte", "achte")

/** „zweite Ausfahrt“, mit [dative] „zweiten Ausfahrt“; jenseits der ausgeschriebenen Ordnungswörter „Ausfahrt N“. */
private fun exitPhrase(n: Int, dative: Boolean = false): String =
    EXIT_ORDINALS.getOrNull(n - 1)?.let { "$it${if (dative) "n" else ""} Ausfahrt" } ?: "Ausfahrt $n"

/**
 * Straßenname des Steps, oder null: [RouteStep.instruction] kann statt eines Namens eine englische Anweisung des
 * Routers sein — die gilt nicht als Name (erkannt an typischen englischen Wendungen und Entfernungsangaben).
 */
fun RouteStep.streetName(): String? = instruction.takeIf { name ->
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

/**
 * Schildzeile zu einem Manöver: Straßennummer und höchstens zwei Ziele der Wegweisung („Nummer · Ziel, Ziel“), aus den
 * OSM-Angaben der Straße hinter dem Manöver. [destinations] hat die Form „Nummer, Nummer: Ziel, Ziel“ oder nennt nur
 * Ziele oder nur Nummern (die zählen dann nicht noch einmal als Ziel); [ref] ist die Nummer der Straße selbst. Ohne
 * Wegweisung nur die Nummer, und die nur, wenn die Straße keinen Namen hat (Autobahn, Bundesstraße) — sonst null: dann
 * sagt der Straßenname mehr.
 */
fun signLine(ref: String, destinations: String, name: String): String? {
    val parts = destinations.split(": ", limit = 2)
    val roads = splitRefs(if (parts.size == 2) parts[0] else ref)
    val towards = parts.last().split(",").map { it.trim() }.filter { it.isNotEmpty() && it !in roads }.distinct().take(2)
    return when {
        towards.isNotEmpty() -> listOf(roads.take(2), towards).filter { it.isNotEmpty() }.joinToString(" · ") { it.joinToString(", ") }
        name.isBlank() && roads.isNotEmpty() -> roads.first()
        else -> null
    }
}

private fun splitRefs(refs: String): List<String> = refs.split(",", ";").map { it.trim() }.filter { it.isNotEmpty() }

/**
 * Nummer der Straße hinter einem Manöver: ihre eigene ([ref]), sonst die erste der Wegweisung ([destinations] in der
 * Form „Nummer, Nummer: Ziel“) — Rampen tragen selbst keine. null = keine Nummer bekannt.
 */
fun roadRef(ref: String, destinations: String): String? =
    (splitRefs(ref) + splitRefs(destinations.substringBefore(": ", ""))).firstOrNull()

/** Ab dieser Entfernung zum nächsten Manöver nennt die Anzeige zuerst die Straße, auf der man bleibt ([stayOnRoadLine]). */
const val STAY_LINE_FROM_M = 2000

/** Anweisungen, die mit einem Hauptwort beginnen: mitten im Satz bleibt ihr Anfang groß. */
private val NOUN_STARTS = setOf("Kreisverkehr", "Ausfahrt", "Gabelung", "Ziel")

/**
 * Textzeile der Anzeige, solange das nächste Manöver [next] noch weit weg ist ([distanceM]): „auf <Straße> bleiben,
 * dann <Manöver>“. Die Schildzeile eines fernen Manövers allein sagt nicht, was bis dahin zu tun ist. Weit heißt:
 * weiter als [STAY_LINE_FROM_M] und als der Punkt, ab dem die Spuren erscheinen ([lanesShownFromM]). null = nah genug,
 * das Ziel selbst (dort steht sein Name), oder die Straße von [current] hat weder Namen noch Nummer: dann gilt die
 * Schildzeile.
 */
fun stayOnRoadLine(current: RouteStep?, next: RouteStep?, distanceM: Double): String? {
    if (next == null || next.maneuver.type == "arrive" || distanceM <= maxOf(STAY_LINE_FROM_M, lanesShownFromM(current, next))) return null
    // die Nummer einer Rampe ist die ihrer Wegweisung, also die der Straße danach
    val road = current?.streetName() ?: current?.takeIf { it.maneuver.type !in RAMP_TYPES }?.ref ?: return null
    val then = if (next.maneuver.type in RAMP_TYPES) listOfNotNull("Ausfahrt", next.ref).joinToString(" ")
        else next.toGermanInstruction().let { if (it.substringBefore(' ') in NOUN_STARTS) it else it.replaceFirstChar { c -> c.lowercase() } }
    return "auf $road bleiben, dann $then"
}

/** Binnen so viel Fahrzeit nach einem Manöver bestimmt das Folgemanöver die Spurwahl mit ([preferLanesForNext]). */
const val LANE_LOOKAHEAD_S = 60.0

/** Manöver ohne Seite, nach der sich eine Spur vorab wählen ließe (nach dem Einfädeln liegen die Spuren ohnehin neu). */
private val NO_LANE_SIDE_TYPES = setOf("roundabout", "rotary", "exit roundabout", "exit rotary", "merge", "arrive", "depart")

/**
 * Gabelung, an der man geradeaus auf der Straße bleibt und nur andere Spuren abzweigen — und zwar weniger, als
 * weiterführen: eine Ausfahrt, an der man vorbeifährt, keine Teilung der Straße.
 */
// ponytail: Spurzahl als Näherung für „Ausfahrt oder Teilung“ (ein Kreuz mit schmalem Abzweig gilt als Ausfahrt);
// genauer ginge es mit der Straßenklasse des Abzweigs, die die Spurdaten nicht enthalten
private fun RouteStep.passesExit(): Boolean {
    val (stay, leave) = laneInfo?.lanes?.partition { it.isRecommended } ?: return false
    return maneuver.type == "fork" && leave.isNotEmpty() && stay.size > leave.size &&
        stay.all { it.directions == listOf("straight") } && leave.none { "straight" in it.directions }
}

/**
 * Spurempfehlungen mit Blick aufs Folgemanöver. Lässt ein Manöver mehrere Spuren zu und folgt binnen
 * [LANE_LOOKAHEAD_S] Fahrzeit ein Manöver zu einer Seite, bleibt nur die äußerste zugelassene Spur auf dieser Seite
 * empfohlen: wer eine andere nimmt, muss gleich danach die Spur wechseln. An einer Ausfahrt nur vorbeizufahren
 * ([passesExit]) zählt dabei nicht als Manöver zu einer Seite — und bleibt selbst nur dann ein Manöver, wenn es so
 * eine Spur zu empfehlen gibt; sonst gäbe es dort nichts zu tun und nichts anzusagen.
 */
// ponytail: Heuristik nach der Seite des Folgemanövers, kennt keine echten Spurverbindungen; bei Fehlempfehlungen
// die Spuren der Folgekreuzung selbst auswerten
fun preferLanesForNext(steps: List<RouteStep>): List<RouteStep> {
    val passing = steps.map { it.passesExit() }
    return steps.mapIndexed { i, step ->
        val lanes = step.laneInfo?.lanes.orEmpty()
        val recommended = lanes.indices.filter { lanes[it].isRecommended }
        var seconds = step.duration
        var j = i + 1
        while (j < steps.size && (passing[j] || !steps[j].isRelevantManeuver())) seconds += steps[j++].duration
        val next = steps.getOrNull(j)?.maneuver
        val side = next?.modifier.orEmpty().takeIf { seconds <= LANE_LOOKAHEAD_S && next?.type !in NO_LANE_SIDE_TYPES }.orEmpty()
        val keep = when {
            recommended.size < 2 -> null
            "right" in side -> recommended.last()
            "left" in side -> recommended.first()
            else -> null
        }
        when {
            keep != null -> step.copy(laneInfo = LaneInfo(lanes.mapIndexed { k, lane -> lane.copy(isRecommended = k == keep) }, keep))
            passing[i] -> step.copy(maneuver = step.maneuver.copy(type = "continue", modifier = "straight"))
            else -> step
        }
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
