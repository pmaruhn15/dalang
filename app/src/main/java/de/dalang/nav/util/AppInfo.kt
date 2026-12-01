package de.dalang.nav.util

import de.dalang.nav.BuildConfig

object AppInfo {
    /**
     * User-Agent für die offenen Community-Dienste (Transitous, Valhalla/OSRM von FOSSGIS): deren Nutzungsbedingungen
     * verlangen App-Name, Version und Kontakt. Kontakt = öffentliche Repo-URL (bewusste Entscheidung).
     */
    val OPEN_DATA_USER_AGENT = "DaLang-Navigation/${BuildConfig.VERSION_NAME} (+https://github.com/pmaruhn15/dalang)"
}
