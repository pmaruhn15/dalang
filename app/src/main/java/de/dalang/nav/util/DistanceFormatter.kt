package de.dalang.nav.util

/**
 * Entfernungen in Listen (Suchergebnisse, POIs). Distanzen der Führung formatiert
 * [de.dalang.nav.navigation.formatDistance] — dort wird gerundet.
 */
object DistanceFormatter {

    /**
     * Einfache Formatierung für Kilometer ohne intelligente Rundung.
     * Wird für Suchergebnisse und POI-Distanzen verwendet.
     *
     * @param kilometers Distanz in Kilometern
     * @return Formatierte Distanz-Zeichenkette (z.B. "850 m", "2.3 km")
     */
    fun formatKilometersSimple(kilometers: Double): String {
        return when {
            kilometers < 1 -> "${(kilometers * 1000).toInt()} m"
            kilometers < 10 -> String.format("%.1f km", kilometers)
            else -> "${kilometers.toInt()} km"
        }
    }
}
