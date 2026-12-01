# ÖPNV mit Begleitung – Aufbau

Stand 11/2026. Der Modus ist verdrahtet (`TRANSIT_ENABLED = true`). Dieses Dokument beschreibt, wie die Teile
zusammenhängen.

## Bausteine

| Datei | Inhalt |
|---|---|
| `transit/TransitModels.kt` | `TransitItinerary` › `TransitLeg` › `TransitStop`, `TransitLine`, `TransitAlert`, `TransitQuery`/`TransitTime`, `localTime()`, `platformOf()` |
| `transit/MotisParser.kt` | MOTIS-JSON → Modelle, Google-Polyline (`precision` aus der Antwort) |
| `transit/TransitRepository.kt` | `plan`, `earlier`/`later`, `refresh` → `TransitResult` (Ok/Error mit `userMessage`) |
| `transit/TransitProgress.kt` | Begleitlogik (rein): `update(now, fix)` → `TransitGuidance` inkl. Ansagen; `refreshIntervalMs` |
| `transit/RealtimeOverlay.kt` | Anbieter-Schnittstelle `RealtimeProvider`, Abgleich (Station + Linie + Soll-Abfahrt), Rangfolge, Cache, Ausfall-Schutz |
| `transit/MvgRealtimeProvider.kt` | MVG München (`departures`, `messages`), inoffiziell/geduldet |
| `transit/VagRealtimeProvider.kt` | VAG Nürnberg/Fürth (PULS-API `abfahrten.json/vgn/{id}`), offen, CC-BY 4.0 |
| `transit/DbRealtimeProvider.kt` | DB OpenBoards (`POST /departures`), Eisenbahn bundesweit; nur mit Zugangsdaten des Nutzers |
| `ui/transit/RealtimeSettingsDialog.kt` | Einstellungen „ÖPNV-Echtzeit“: Hauptschalter, MVG, VAG, DB-Zugangsdaten mit Prüfung |
| `transit/TransitController.kt` | Zustand und Ablauf: Suche, Blättern, Zeitwahl, Auswahl, Begleitung, Auffrischung, Fußweg-Führung, Neuplanung (`TransitUiState`) |
| `ui/transit/TransitPanel.kt` | Panel in `MainActivity`: Vorschau (Umschalter, Zeitwahl, Liste) bzw. Begleit-Panel mit Zeitleiste und Neuplanungs-Vorschlägen |
| `ui/transit/TransitConnectionList.kt` | `TransitPreviewContent` (Liste ↔ Zeitleiste, früher/später, Start), `TransitAttribution` |
| `ui/transit/TransitTimeline.kt`, `TransitCompanionPanel.kt`, `TransitComponents.kt` | Zeitleiste, Panel unterwegs, Abzeichen/Verspätung |
| `ui/transit/TransitMapLayers.kt` | `show(style, itinerary, isDark)` / `clear(style)` für MapLibre; `mapItinerary` (was die Karte während der Begleitung zeigt) |
| `ui/components/AppDialog.kt` | Dialog im App-Stil für Rückfragen und kleine Einstellungen (Begleitung beenden, ÖPNV-Echtzeit, Benachrichtigung, Debug-Upload) |

## Wer ruft wen

- **`MainViewModel`** besitzt `transit: TransitController` und stößt ihn an:
  `requestRoute` (Zweig TRANSIT) → `open(ziel, name)`; jeder andere Modus, ein neues Ziel und `clearRoute` → `close()`;
  jeder GPS-Fix → `onFix(roh, geglättet)`; während der Begleitung ein 1-s-Takt → `tick()`.
  Die Android-Seite steckt in `TransitEffects` (im ViewModel): Sprachausgabe und Benachrichtigung über den
  `NavigationService`, Fahrtenschreiber (`mode = transit`), Start/Stopp des Vordergrund-Dienstes.
- **`MainActivity`** liest `viewModel.transit.state` und zeigt `TransitPanel`; die Bedienung (Auswahl, Blättern, Zeit,
  Start, Neuplanung) geht direkt an den Controller, ✕ an `viewModel.clearRoute`.
- **`MapViewComposable`** bekommt `transitItinerary = mapItinerary(state.shown, guidance, Fußroute aktiv)` (gewählte bzw.
  begleitete Verbindung) und auf Fußwegen der Begleitung die Fußroute als `route` mit `isNavigating = true`,
  `travelMode = WALK` (Kamera wie im Fuß-Modus). `mapItinerary` lässt den Fußabschnitt weg, über den gerade die Fußroute
  führt (sonst lägen zwei Linien für denselben Weg auf der Karte), und die schon passierten Zwischenhalte. Halte sitzen
  auf der Linie ihrer Fahrt (`stopOnLine`); ein kurzer gestrichelter Strich verbindet die Haltestellen-Koordinate und
  nach einem Ausstieg den Beginn der Fußroute damit.
- **Kamera-Rand:** `MainActivity` misst Vorschau, Fahr-, Lade- und ÖPNV-Panel (`onSizeChanged`, je Art und Lage
  getrennt: `MapPanel`) und gibt der Karte, was das sichtbare verdeckt (`MapObstruction.ofShown`: unten die Höhe, im
  Querformat die Spalte links). Ist die Art gerade erst gewechselt und noch nicht gemessen, schätzt die Karte
  (`MapObstruction.estimated`). Fahransicht und Übersicht passen sich an; der Debug-Knopf rückt nach oben, sobald das
  Panel bis an ihn heranreicht (`NavCameraState.fabOnTop`) — unter die Zwischenziel-Anzeige, wenn dort eine steht
  (`fabDropPx`) —, der Kompass-Knopf weicht ihm aus (`compassMargins`). Am Ziel schwenkt die Kamera nicht zurück auf die ganze Verbindung.

## Ablauf

1. **Vorschau.** `open` sucht ab jetzt vom frischen Standort (`routingOrigin`). Ohne Fix wartet die Suche 10 s auf den
   ersten und nimmt dann die letzte bekannte Position („Ungefährer Standort“; Auto/Rad/Fuß warten weiter auf GPS).
   Die Liste zeigt erst die Transitous-Antwort, das Overlay kommt nach. Äußeres Zeitlimit 10 s je Aufruf (Sicherheitsnetz
   über dem Zeitlimit je Anfrage im Overlay): danach steht in der Quellenzeile „Echtzeit gerade nicht verfügbar“, und es
   gibt genau einen zweiten Versuch — der bringt mit, was die Anbieter inzwischen geliefert haben (Cache des Overlays).
   Gekuppelte Zugteile (zwei Linienäste fahren vereinigt weiter: zwei Trip-IDs, gleicher Fahrplan) fasst `mergeTwins` zu einer
   Karte zusammen: gleiche Linie, gleicher Ein- und Ausstieg, Soll-Abfahrt und -Ankunft höchstens 60 s auseinander;
   Verstärker fahren Minuten versetzt und bleiben eigene Karten. Zusammengefasst wird erst mit den Live-Daten (Liste und
   Neuplanung): fällt ein Zugteil aus, bleibt der andere. Im Querformat scrollt die Spalte über der Aktionszeile, „Begleitung
   starten“ bleibt unten stehen (ebenso „Navigation starten“ in der Auto/Rad/Fuß-Vorschau). Ausgefallene
   Verbindungen sind gekennzeichnet und lassen sich nicht starten; die Vorauswahl weicht ihnen aus. Im Leerlauf gibt es
   keine Abfragen. Koordinaten gehen mit 5 Nachkommastellen (~1 m) an die Auskunft.
2. **Begleitung.** `start` legt eine `TransitProgress` an. `tick`/`onFix` liefern `TransitGuidance`; Ansagen,
   Benachrichtigung und Fahrtenschreiber-Ereignisse (`transitSelected`, `transitPhase`, `transitStop`, `transitAnnounce`,
   `transitRefresh`, `transitWalk`, `transitReplan`, `transitArrived`, `transitEnd`) gehen über `TransitEffects`.
   Der Bildschirm bleibt wie bei der Navigation an, solange die App sichtbar ist (`TransitUiState.keepScreenOn`, bis zur
   Ankunft); der Betrieb mit ausgeschaltetem Bildschirm (unten) bleibt davon unberührt.
3. **Auffrischung** im Takt von `TransitProgress.refreshIntervalMs` (60 s vor Abfahrt/Umstieg, sonst 5 min, ohne Netz
   verdoppelt; keine auf dem Fußweg zum Ziel). Sie läuft auch nach Ausfall/„verpasst“ und nach dem Schließen des
   Vorschlags weiter — nur so korrigiert sich ein falscher Ausfall. Weg: `refresh-itinerary`; liefert das die Verbindung
   nicht, höchstens alle 5 min die Suche (`/plan`), nach zwei erfolglosen Rückfällen nur noch das Overlay. Das Overlay
   gilt den noch nicht bestiegenen Fahrten; die Zeiten der laufenden Fahrt behält `TransitProgress.updateItinerary`
   (eine Overlay-Verspätung fällt nicht auf den Fahrplan zurück). Ein Ausfall, den nur ein Anbieter gemeldet hat, bleibt
   stehen, solange der Anbieter nichts sagt (Zeitlimit, Fehler, Pause) — erst seine ausdrückliche Korrektur nimmt ihn zurück.
4. **Fußwege** ab 100 m (zur Haltestelle, Umstieg im Freien, zum Ziel): Route des Fuß-Modus (`RoutingProfile.WALK`) zum
   Ende des Abschnitts, `RouteProgress` mit `Guidance.WALK`, Ansagen über `dueAnnouncement` — dieselbe Führung wie im
   Modus „Zu Fuß“. Nur mit brauchbarem GPS. Die Zeit („Geh jetzt los“, „Beeil dich“) überwacht weiter `TransitProgress`.
   - **Nur im Gehtempo** (`WalkPace`, 0,4–4,5 m/s: langsames Gehen bis Lauf zum Anschluss): bei Fahrtempo keine
     Routen-Anfrage, kein „Neue Route“, keine Ankunft aus der Fußführung; Abbiege-Ansagen auch nicht im Stand und nicht
     in den Sekunden nach Fahrtempo. Hält das Fahrtempo an, ruht die Fußführung (Fußroute weg, Karte zeigt die
     Verbindung), bis man wieder einige Sekunden am Stück geht.
   - **Ausstieg vorläufig** (`TransitGuidance.alight` = `PROVISIONAL`; bestätigt wird er nur, wenn man weggeht — wer
     stehen bleibt, bleibt vorläufig): die Fußroute wird geladen und gezeigt, angesagt und neu berechnet wird erst nach
     der Bestätigung oder sobald man `WalkPace.RESUME_S` am Stück gegangen ist (`WalkPace.walked`, gilt dann auch im
     Stand weiter). Panel, Benachrichtigung und die Ansagen der Begleitlogik zur nächsten Fahrt hängen nicht daran.
     `REVERTED` (bzw. Rückkehr in die Fahrt, auch über mehrere Abschnitte zurück): Fußroute, Ansage-Merker und
     laufende Anfrage fallen weg.
   - **Route verlassen:** neue Route in Gehrichtung (`MovementCourse.recentCourseDeg`: der letzte gültige Kurs gilt kurz
     weiter, damit Ampel und Ecke die Richtung nicht löschen), sonst einmal der Weg zurück („Bitte umkehren“), danach die
     **Luftlinie**: im Panel benannt, auf der Karte gestrichelt, der Rest als Luftlinie ausgewiesen; der Fußweg der
     Auskunft bleibt dabei sichtbar. „In Gehrichtung“ = Nettofortschritt über die ersten 50 m der Route (`startsAlong`).
5. **Neuplanung.** Grund = `TransitGuidance.replanReason` (`MISSED`, `CANCELLED`, `WRONG_TRIP`, `MISSED_ALIGHT`,
   `LEFT_EARLY`). Der
   Controller sucht einmal und zeigt bis zu drei Vorschläge. Ein Tipp wählt einen Vorschlag: er wird angesagt und nach
   `REPLAN_UNDO_S` übernommen, ein zweiter Tipp in dieser Zeit nimmt die Wahl zurück (der Bildschirm bleibt an — in der
   Tasche tippt es sich von selbst). Aus einer laufenden Fahrt heraus gilt die neue Verbindung ab dem Ausstieg. Bei
   `WRONG_TRIP`, `MISSED_ALIGHT` (am Ausstieg sitzen geblieben) und `LEFT_EARLY` (unterwegs ausgestiegen; den Grund gibt
   es nur zu Fuß, ohne Empfang startet die Suche am letzten bekannten Ort) wird ab der aktuellen Position und ab jetzt gesucht,
   und die Wahl gilt gleich; steigt man danach aus (die Begleitlogik hält den Grund auch zu Fuß), sucht der Controller
   einmal neu ab dem Ort zu Fuß und ersetzt die Vorschläge aus dem Fahrzeug — aber erst, wenn der Ausstieg gesichert
   ist (`alight` = `CONFIRMED`, seit dem Ausstieg `WalkPace.RESUME_S` Gehen am Stück, oder `REPLAN_AFOOT_WAIT_S` ohne
   Zurücknahme: wer stehen bleibt, bleibt für die Begleitlogik vorläufig): ein Halt, der nur vorläufig als Ausstieg
   gilt, löst weder Suche noch Ansage aus, und nach einer Zurücknahme gilt das für den nächsten Ausstieg von vorn.
   `LEFT_EARLY` ist strenger: gesucht wird nur bei `CONFIRMED` — Gehen und Warten belegen dort nichts (im Schritttempo
   rollt auch ein Fahrzeug); solange der Befund vorläufig ist, fragt das Panel nur („Unterwegs ausgestiegen?“).
   `WRONG_TRIP` gibt es auch vor dem Einstieg (am Einstieg gewartet, mit einem anderen Fahrzeug weg): Phase bleibt
   `WAIT`/`TRANSFER`, `alight` ist `null`; der Controller behandelt das wie die falsche Fahrt (`inVehicle`): Suche ab
   der Position im Fahrzeug, und einmal neu, sobald man wieder geht. Nach einem Fehler
   (Netz, Dienst) wiederholt er von selbst mit wachsendem Abstand: 60 s, 2, 4, 8, dann höchstens 15 min. „Keine
   Verbindung gefunden“ wird nicht von selbst wiederholt (nur „Erneut suchen“). Nimmt die Begleitung den Grund zurück
   (doch eingestiegen, Anbieter korrigiert den Ausfall), verschwindet der Vorschlag, eine laufende Suche wird
   abgebrochen. Der Controller sagt die Rücknahme an: „Entwarnung: Die Verbindung fährt doch wie geplant.“ (Ausfall)
   bzw. dringend „Doch richtig: Du bist in der …“ (falsche Fahrt, solange man noch drin sitzt). Gegen Flattern
   (Anbieter widersprechen sich, GPS pendelt): ein Ausfall gilt erst als zurückgenommen, wenn ihn zwei Auffrischungen in
   Folge nicht mehr melden (`UNCANCEL_ROUNDS`); kehrt derselbe Grund binnen 5 min nach der Rücknahme wieder
   (`REPLAN_REPEAT_S`), kommt der alte Vorschlag zurück — ohne neue `/plan`-Anfrage und ohne neue Ansage.
   Bei „Anschluss gefährdet“ sucht erst der Knopf.
6. **Ende.** ✕ (mit Rückfrage) oder Moduswechsel: `close` → Dienst und Fahrtenschreiber stoppen. Am Ziel zeigt das Panel
   die Zusammenfassung (`TransitArrival` → `arrivalSummary`: „Angekommen 10:42 · 23 min unterwegs“, „3 min früher als
   geplant · Tram 1“). „Unterwegs“ zählt ab „Begleitung starten“ (Weg zur Haltestelle und Warten gehören dazu), verglichen
   wird mit der Ankunft der beim Start gewählten Verbindung; ohne GPS gilt das Fahrplan-Ende („Ankunft laut Fahrplan“).
   `ARRIVED_LINGER_S` = 60 s nach der Ankunft gibt `finish` Dienst, Wake-Lock, Standort und Fahrtenschreiber frei
   (`TransitUiState.finished`, `companion` = false) — die Anzeige bleibt stehen, bis ✕, „Zurück“ oder ein neues Ziel sie
   schließt.

## Schwellen und Ansagen der Begleitung (`TransitProgress`)

| Konstante | Wert | Bedeutung |
|---|---|---|
| `NOT_THERE_S` | 180 s | an der Haltestelle, Abfahrt so lange überfällig, nicht eingestiegen → „… ist noch nicht da, sie verspätet sich offenbar.“ (kein „verpasst“) |
| `MISSED_AT_STOP_S` | 480 s | an der Haltestelle so lange nach der Abfahrt ohne Einstieg → verpasst |
| `UNBOARD_AFTER_S` / `UNBOARD_MAX_M` | 150 s / 500 m | nach der Uhr eingestiegen, das GPS zeigt aber so lange nach der Abfahrt noch den Einstieg → Einstieg zurücknehmen. Nicht mehr, sobald die Fahrt per GPS den ersten Halt passiert hat oder so weit gekommen ist (die Linie kann wieder am Einstieg vorbeiführen) |
| `GPS_HOLD_S` | 60 s | so lange nach einem GPS-Fix an der Haltestelle gilt man nicht allein nach der Uhr als eingestiegen |
| `WRONG_TRIP_M` / `_FIXES` / `_MIN_S` | 300 m / 5 / 15 s | beim Fahren so weit neben der Linie, so viele gute Fixes in Folge, über mindestens so lange → falsche Fahrt |
| `WRONG_BACK_M` / `WRONG_BACK_FIXES` | 200 m / 3 | mit Fahrtempo so weit hinter dem schon erreichten Punkt der Linie, über `WRONG_TRIP_MIN_S` und so viele Fixes, und der Rückstand ist dabei nicht kleiner geworden (Gegenrichtung; einzelne Fixes dürfen ruckeln, wer nach einem Sprung nach vorn wieder aufholt, fährt vorwärts) → falsche Fahrt. Nicht, wenn der Fix ebenso an den Teil der Linie voraus passt (Hin- und Rückweg auf derselben Trasse) |
| `ALONG_JUMP_M` | 300 m | ein Fix weiter voraus als das setzt den Fortschritt erst, wenn der nächste ihn bestätigt (Ausreißer nach einer Empfangslücke) |
| `BOARD_EARLY_S` / `BOARD_PROGRESS_M` / `BOARD_UNSEEN_M` / `BOARD_UNSEEN_FIXES` | 120 s / 100 m / 300 m / 3 | Einstieg per GPS: Reihe von Fixes an der Linie, vorwärts, ab dem Einstieg oder über 100 m; Fahrtempo zählt nur über 100 m Strecke, nicht an einem einzelnen Fix. Mehr als 120 s vor der Abfahrt ist es eine frühere Fahrt: nur mit Fahrtempo, und nur, wer am Einstieg gewartet hat und von dort lückenlos gesehen losfährt — oder nach einer Empfangslücke (Bahnsteig im Tunnel), wer davor am Einstieg war und danach 300 m mit mindestens 3 Fixes in Folge mit Fahrtempo an der Linie gesehen wird; was in der Lücke zurückgelegt wurde, zählt nicht. Wer von Anfang an auf der Linie unterwegs ist, ist nicht eingestiegen. Die frühere Fahrt wird begleitet, die Echtzeit der geplanten gilt für sie nicht; wird der Einstieg zurückgenommen, gelten wieder die Zeiten von vorher |
| `STRAY_M` | 300 m | am Einstieg gewartet und mit Fahrtempo (zwei Fixes in Folge) so weit von ihm weg, und dabei mehr als `WRONG_TRIP_M` neben der Linie (näher kann eine grobe Geometrie neben dem echten Weg liegen) → anderes Fahrzeug: `WRONG_TRIP` schon vor dem Einstieg und vor der Abfahrtszeit (nicht bei Ausfall oder nach „verpasst“); zurück am Einstieg oder eingestiegen ist es vorbei |
| `TRANSFER_DWELL_S` | 90 s | so lange nach dem Ausstieg am Umstiegshalt gewesen: wer dann dicht an der Linie des Anschlusses losfährt, sitzt im Anschluss (auch in einem früheren, auch in Fahrtrichtung der verlassenen Fahrt) — kein „sitzen geblieben“ |
| `ANCHOR_LATE_S` | 60 s | Die Zeiten der Fahrt hängen an Beobachtungen an ihren Halten, gemessen an den Zeiten ohne GPS; jede ersetzt die davor (`TransitProgress.itinerary` trägt sie, die Zeitleiste zeigt sie, Fußwege danach und das Ende der Verbindung wandern mit). Abfahrt (Einstieg; oder am Halt gestanden und lückenlos gesehen wieder in Fahrt): gegen die Abfahrtszeit, früher wie später. Am Halt gesehen (im Stand, oder einzeln und lückenlos in Fahrt gezählt): nur außerhalb des Fensters Ankunft … Abfahrt — im Stand wächst die Verspätung so mit, ein planmäßiger Aufenthalt und die Lage des Handys im Zug verschieben nichts. Nicht gesehen (erster Fix nach einer Lücke, mehrere Halte auf einmal) verschiebt nichts. Gefahrene Abschnitte behalten ihre Zeiten über spätere Live-Daten hinweg |
| `LEFT_SLOW_RAIL_S` / `LEFT_SLOW_STREET_S` / `LEFT_FIXES` | 120 s / 240 s / 2 | unterwegs ausgestiegen (`LEFT_EARLY`), nur mit GPS und nur zusammen: so lange kein Fahrtempo (ein einzelner schneller Fix beendet die Frist nicht; am Halt läuft sie frühestens ab dessen Abfahrtszeit — ein planmäßiger Aufenthalt ist kein Befund); davon `ALIGHT_WALKING_S` Gehtempo, gezählt zwischen Fixes in Folge; seit Beginn an der Linie zurück oder quer zu ihr versetzt um mehr als `ALIGHT_LATERAL_M` plus die mittlere Ungenauigkeit beider Fixes, an so vielen Fixes in Folge — quer nur, wenn mehr als halb so weit quer wie nach vorn (Gleiswechsel, Umleitung in flachem Winkel sind kein Ausstieg). Gemessen wird die Änderung der Lage, nicht der Abstand zur Linie |
| `LEFT_CONFIRM_M` / `ALIGHT_PROVISIONAL_MAX_S` | 150 m / 300 s | `LEFT_EARLY` ist zunächst vorläufig (Grund steht, keine Suche) und billig zurückzunehmen: zwei Fixes in Folge mit Fahrtempo genügen, auch nach der Bestätigung. Bestätigt erst mit zwei Fixes in Folge ohne Fahrtempo so weit neben der Linie oder nach so langer Zeit ohne Zurücknahme; Gehen allein bestätigt nicht Vorläufig auch ohne Versatz quer zur Spur, wer nach Ablauf der Frist mehr als `ON_LINE_M` neben der Linie ist: dort fährt die Fahrt nicht, und die Uhr hielte sonst ohne Ende. |
| `CLOCK_HOLD_S` | 60 s | frische Fixes mehr als `ON_LINE_M` neben der Linie und so lange kein Fahrtempo → die Uhr zählt keine Halte und beendet die Fahrt nicht am geplanten Ausstieg. Ohne Empfang läuft sie wie sonst, fehlender Empfang allein beendet keine Fahrt |
| `LEFT_WALK_M` | 1000 m | unterwegs ausgestiegen, es folgt keine Fahrt mehr und der geplante Ausstieg liegt höchstens so weit weg → zu Fuß weiter ohne Neuplanung; die Ankunft stellt dann nur GPS fest |
| `ARRIVE_NO_GPS_S` | 300 s | ohne GPS so lange nach der Ankunftszeit → „Voraussichtlich am Ziel.“ |
| `ARRIVE_DEST_M` | 20 m | „Ziel erreicht“ per GPS: Luftlinie zum Zielpunkt (bzw. über die Fußführung, `walkGuideArrived`); `ARRIVE_M` ist entfallen |
| `ALIGHT_ZONE_TRAM_M` / `ALIGHT_ZONE_TRAIN_M` | 50 m / 120 m | Haltezone am Ausstieg (Tram/Bus bzw. Züge/U-Bahn): erst dort entscheidet das GPS über den Ausstieg; `ALIGHT_ALONG_M` ist entfallen |
| `ALIGHT_STOPPED_MS` / `ALIGHT_STOPPED_FIXES` | 1,0 m/s / 2 | ausgestiegen, wenn das Fahrzeug in der Haltezone steht (so viele Fixes in Folge darunter) … |
| `ALIGHT_LATERAL_M` / `ALIGHT_WALK_MAX_MS` | 25 m / 3 m/s | … oder man so weit seitlich der Linie mit Gehtempo unterwegs ist. Fuß-Ansagen erst danach |
| `ALIGHT_CONFIRM_S` / `ALIGHT_REVERT_FIXES` / `ALIGHT_REVERT_MOVE_M` | 60 s / 3 / 50 m | frühestens so lange nach dem Ausstieg gilt er als bestätigt, und nur, wenn man weggegangen ist (`TransitGuidance.alight`); so viele Fixes mit Fahrtempo und so viel Weg nehmen einen vorläufigen Ausstieg zurück. Einzelheiten der Ausstiegs-Erkennung: KDoc in `TransitProgress` |
| `MISSED_ALIGHT_M` / `MISSED_ALIGHT_MIN_MS` | 150 m / 3 m/s | so weit hinter dem Ausstieg und noch so schnell → Ausstieg verpasst (`MISSED_ALIGHT`) |
| `REMIND_BEFORE_S` / `REMIND_LIVE_S` / `REMIND_QUIET_S` | 120 s / 45 s / 240 s | Warte-Erinnerung so kurz vor der Abfahrt (mit Echtzeit kürzer), nur wenn zu dieser Fahrt so lange nichts gesagt wurde |
| `AT_DEPARTURE_S` | 30 s | „zur Abfahrt am Steig“: bis so lange nach der Abfahrtszeit dort gesehen („noch nicht da“ nur dann) |
| `ANCHOR_LATE_S` | 60 s | Einstieg per GPS so viel nach der Abfahrtszeit → Zeiten der Fahrt ab dem Einstieg verankern |
| `MAX_SPEED_MS` / `ALONG_SLACK_M` | 100 m/s / 30 m | Fortschritt entlang der Linie wächst je Sekunde höchstens so viel (Ausreißer im Rohfix) |

Weitere Ansagen: „… kommt in … Minuten.“ bzw. mit Echtzeit „… kommt jetzt.“ (Erinnerung beim langen Warten),
„Ausstieg an … verpasst. Steig am nächsten Halt aus, eine neue Verbindung wird gesucht.“ (sitzen geblieben),
„Du bist offenbar nicht in der …. Neue Verbindung ab hier wird gesucht.“ (falsche Fahrt, auch Gegenrichtung),
„Du fährst früher als geplant. … Stationen bis …, etwa … Minuten.“ (frühere Fahrt bestiegen), „Beeil dich: … fährt in
… Minuten.“ statt „Geh jetzt los: …“, wenn es schon beim Losgehen knapp ist (sonst frühestens `HURRY_QUIET_S` danach), „Du bist in
der …, die Begleitung geht weiter.“ (Erholung nach „verpasst“), „Nächster Halt …, sitzen bleiben: die Fahrt geht als …
weiter.“ (Durchbindung). Die Warnzeile im Panel folgt dem Grund (`companionWarning`): „Anschluss verpasst“ /
„… verpasst“, „… fällt aus“ (Linie der ausfallenden Fahrt, auch wenn es der Anschluss dahinter ist), „Falsche Fahrt? Neue
Verbindung ab hier“, „Ausstieg verpasst – neue Verbindung ab hier“, „Unterwegs ausgestiegen – neue Verbindung ab hier“
(vorläufig: „Unterwegs ausgestiegen?“).
Wer nach „verpasst“ oder einem Ausstieg an anderer Stelle auf eigenem Weg am Ziel ankommt, ist angekommen (`ARRIVE_DEST_M`).

## Protokoll

Knappe Zeilen im App-Log (`CrashLogger`, Präfix „ÖPNV:“) für Gerätetests: Suche und Blättern (Dauer, Anzahl, Fehlerart),
jeder Overlay-Aufruf (je Anbieter: Anfragen, erkannte Fahrten, davon Prognose/Ausfall/Gleis/Meldung; dazu die Anbieter,
deren Daten in die Anzeige einfließen — „erkannt“ und „mit Prognose“ sind so unterscheidbar; Dauer oder Zeitlimit; Fehler
und Pausen je Anbieter schreibt `RealtimeOverlay`), jeder passierte Halt (per GPS oder geschätzt), Ankunft, Auffrischung (Weg: refresh-itinerary / Suche / nur Overlay, Dauer, Ergebnis),
Neuplanung (Grund, Vorschläge, nächster Versuch), Phasenwechsel, Ansagen, Fußroute, Beginn und Ende der Begleitung;
Wake-Lock (`NavigationService`) und Standort-Takt (`MainViewModel`). Nie Koordinaten, nie Zugangsdaten, keine
Fehlertexte von Ausnahmen.

## Echtzeit-Overlay

- Transitous fehlen außerhalb Berlins Ausfälle, U-Bahn-/Tram-Echtzeit und Gleisnummern (geprüft 11/2026).
  Das Overlay legt die Angaben eines Anbieters über die Abschnitte: `cancelled`, Abfahrt (und um dieselbe
  Verspätung die Ankunft), Gleis („Gleis n“ → `platformOf` zeigt es an), Hinweise zur Fahrt und Meldungen als `alerts`.
- Abgleich: Station (aus der DELFI-`stopId`) + Linie + Soll-Abfahrt ± 60 s; bei mehreren Kandidaten Steig, dann
  Fahrtziel. Mehrdeutig und widersprüchlich → kein Abgleich.

| Anbieter | Zuständig für | Liefert | Zugang |
|---|---|---|---|
| DB | S-Bahn, Regional-, Fernverkehr an jedem deutschen DELFI-Halt (`dhids` = Stations-DHID) | Prognose, Haltausfall/Fahrtausfall, Soll- und Ist-Gleis, Störungstext, Verspätungsgrund | `DB-Client-Id` + `DB-Api-Key` des Nutzers; ohne sie inaktiv |
| MVG | alle Verkehrsmittel an Halten der MVV-Kreise | Prognose (S/Regio/Bus teils), Ausfall, Gleis, Hinweise, Meldungen zur Linie | offen, nur geduldet |
| VAG | alle Verkehrsmittel an Halten in Nürnberg/Fürth (VGN-Kennung = Mittelteil der DHID) | Prognose, Gleis (Bahnen), Sonderinformationen — **keine Ausfälle** | offen, CC-BY 4.0 |

- **Rangfolge** = Reihenfolge der Liste in `MainViewModel` (DB, MVG, VAG). Je Fahrt wird der erste zuständige Anbieter
  gefragt, der nächste nur, wenn der davor scheitert oder die Fahrt nicht kennt. Für die Eisenbahn gewinnt also die DB
  (Betreiber der Infrastruktur: echte Gleise, Haltausfälle; MVG und VAG haben diese Züge nur aus zweiter Hand), für
  U-Bahn, Tram und Bus der Verbund. Eine Fahrt hat immer genau eine Quelle — gemischt wird nie.
- Sparsam: nur für übergebene Verbindungen, eine Anfrage je Einstiegs-Station und 20-min-Fenster, höchstens 8 je Aufruf,
  Abfahrten 50 s und MVG-Meldungen 30 min im Cache; Meldungen nur für die gewählte Verbindung (Detailansicht, Begleitung).
- Zeit: jede Anfrage hat `REQUEST_TIMEOUT_MS` = 3000 ms, Überschreitung zählt als Fehler (Pause, nächster Anbieter). Die
  Anfragen einer Runde laufen parallel, je Anbieter höchstens `PARALLEL_PER_PROVIDER` = 3. Darüber liegt das äußere
  Limit des Controllers (`OVERLAY_TIMEOUT_MS` = 10 s) nur als Sicherheitsnetz.
- Anzeige: „pünktlich“ nur bei echter Echtzeit des Anbieters; ohne Abweichung und ohne Echtzeit steht dezent „laut
  Fahrplan“ (`delayLabelText`) — in Liste, Zeitleiste und Begleitung.
- Robust: Fehler oder geändertes Format → Verbindungen unverändert; nach 3 Fehlern in Folge 10 min Pause je Anbieter.
- Netz: der gemeinsame HTTP-Client (`TransitRepository.defaultClient`, auch für die Anbieter) nimmt IPv4 zuerst und
  wartet höchstens 4 s auf die Verbindung. api.transitous.org und www.mvg.de haben AAAA-Einträge; OkHttp 4 probiert
  Adressen nacheinander, eine nicht erreichbare IPv6-Adresse kostet sonst den ganzen Verbindungs-Timeout — wie beim
  Auto-Router (`RouteRepository.ipv4First`).
- Einstellungen „ÖPNV-Echtzeit“ (`RealtimeSettingsDialog`): Hauptschalter, MVG, VAG, DB-Zugangsdaten. Die Zugangsdaten
  stehen nur in den SharedPreferences und in den Kopfzeilen der Anfrage — nie in URL, Log, Debug-Report, Fahrtenschreiber.
- **DB OpenBoards ist nie gegen den echten Dienst gelaufen** (kein Schlüssel): umgesetzt nach Anleitung und OpenAPI 1.0.3;
  die Test-Antwort ist nach dem Schema gebaut. Erste echte Prüfung: „Speichern und prüfen“ im Dialog.
- Weiterer Verbund: `RealtimeProvider` implementieren (`stationKey` entscheidet die Zuständigkeit) und in die Liste aufnehmen.

## Anzeige-Regeln

- „pünktlich“/live nur bei echter Prognose (`TransitStop.realtime`: MOTIS `PREDICTED`/`OBSERVED` oder Overlay-Prognose),
  sonst „laut Fahrplan“.
- Gleis nur, wo es verlässlich ist: Regional-/Fernverkehr, „Gl…“-Schreibweise oder aus dem Overlay (`platformOf`).
- Attribution: `TransitAttribution` nur in der Vorschau (Link https://transitous.org/sources/, OSM, „Echtzeit: MVG, DB“ —
  die Anbieter, deren Daten wirklich in die Anzeige einfließen: `RealtimeOverlay.Result.sources`) und der Link im
  Über-Dialog. Im Begleit-Panel steht keine Quellenzeile.
- Fortschritt der Fahrt: `stopStates` (aus `TransitGuidance.nextStopIndex`) gibt je Halt passiert / nächster / voraus. Die
  Zeitleiste zeigt die Zwischenhalte als Punkte auf der Leiste (passierte Strecke und Halte abgeblendet, der nächste mit
  Ring), das Begleit-Panel dieselbe Leiste in einer Zeile (`RideProgressStrip`), die Karte die Zwischenhalte als kleine
  Punkte in Linienfarbe — passierte fallen dort weg. Die aufgeklappte Zeitleiste schließt bei jedem Phasen-/Abschnittswechsel.
- Restweg auf Fußwegen: mit Fußroute der Führung deren Rest (`walkRemainingM`), sonst der Wert der Begleitlogik — Panel
  und Benachrichtigung zeigen dieselbe Strecke wie Karte und Abbiegezeile.

## Bildschirm aus

- Der Vordergrund-Dienst (`foregroundServiceType="location"`) hält den Prozess am Leben und erlaubt Standort und Netz
  im Hintergrund — die CPU hält er nicht wach. Solange jede Sekunde ein GPS-Fix kommt, fällt das nicht auf; ohne Fixes
  (U-Bahn) schliefe das Gerät ein, und Takt, Auffrischung und Benachrichtigung blieben stehen.
- Deshalb hält `NavigationService` während der ÖPNV-Begleitung einen `PARTIAL_WAKE_LOCK` (`EXTRA_WAKE_LOCK`, frei bei
  `ACTION_STOP`/`onDestroy`, Obergrenze 6 h). Auto/Rad/Fuß halten keinen.
- Akku, weil die CPU dabei wach bleibt:
  - im Hintergrund beim Warten und Fahren nur alle 5 s ein Fix (`MainViewModel.updateLocationRate`), zu Fuß und mit
    sichtbarer Karte jede Sekunde;
  - der Kompass läuft nur mit sichtbarer Karte (`onUiVisible`);
  - der Fahrtenschreiber zeichnet im Modus `transit` keine IMU auf (GNSS und Ereignisse reichen; Auto unverändert, dort
    liest der Tunnel-Schätzer mit);
  - endet die Begleitung im Hintergrund, stoppen die Standort-Updates.
- Jeder GPS-Fix geht **roh** an `TransitController.onFix` — vor der Rückkehr des Glätters, der Sprünge über 250 km/h,
  ungenaue Fixes und den ersten nach dem Tunnel verwirft. Nur die Fußweg-Führung nimmt die geglättete Position.
- Ende: `ACTION_STOP` nimmt die Benachrichtigung immer weg (`stopForeground(REMOVE)`; der Dienst bleibt ans ViewModel
  gebunden und lebt weiter), `updateNotification` zeigt danach nichts mehr an; der nächste `ACTION_START` baut sie neu auf.
- „Zurück“ während Navigation oder Begleitung schickt die App in den Hintergrund (`backAction`), statt auf Android 10/11
  die Activity und damit die Führung zu beenden.

## Prozess-Tod

Die Begleitung lebt im `MainViewModel` (TransitController, TransitProgress) und wird **nicht wiederhergestellt**. Beendet
das System den Prozess (Speicherdruck; der Vordergrund-Dienst macht das unwahrscheinlich, schließt es aber nicht aus) oder
wischt der Nutzer die App weg, ist die Begleitung weg: `NavigationService` ist `START_NOT_STICKY` und stoppt sich bei einem
Neustart ohne Intent selbst, der Wake-Lock fällt mit dem Prozess. Nach dem nächsten Start steht die App ohne Ziel da; der
Fahrtenschreiber schließt die Fahrt als `incomplete` ab (`recoverIncomplete`). Wiederherstellen hieße: gewählte Verbindung
(Itinerary-ID, Suchanfrage) und Abschnitt persistieren und beim Start per `refresh-itinerary` neu laden — nicht umgesetzt.

## Geheimnisse

API-Keys und Zugangsdaten (HERE, MapTiler, DB, Routing-Server- und Upload-Adresse) liegen in einer eigenen Prefs-Datei
(`SettingsRepository.SECRETS_NAME`), die `res/xml/data_extraction_rules.xml` und `full_backup_content.xml` vom
Cloud-Backup und von der Geräte-Übertragung ausnehmen. Werte aus älteren Versionen zieht `migrateSecrets` beim Start um.
**Nach einem Gerätewechsel (oder Neuinstallation) müssen die Schlüssel neu eingegeben werden** — HERE-Key und
DB-Zugangsdaten kommen nicht aus dem Backup zurück; ohne sie läuft die App mit den offenen Diensten weiter (kein
HERE-Verkehr, DB-Echtzeit inaktiv). Der Über-Dialog sagt das auch.

## Backup

Die Regeln sind eine Positivliste: gesichert und übertragen werden nur die SharedPreferences
(Einstellungen, gespeicherte Ziele) ohne die Geheimnis-Datei. Draußen bleiben damit Fahrtaufzeichnungen
(`filesDir/trips`, GPS-Spuren), Stimmmodelle (`filesDir/piper`, sprengten das 25-MB-Kontingent — dann fiele das Backup
ganz aus), `crash_log.txt`, der Kachel-Cache von MapLibre und alles unter `getExternalFilesDir` (debug_reports, GPX).
Wer künftig eine Datei sichern will, muss sie ausdrücklich einschließen.

## Benachrichtigungs-Berechtigung

Ab Android 13 ist die Benachrichtigung von Navigation und Begleitung ohne `POST_NOTIFICATIONS` unsichtbar (der
Vordergrund-Dienst läuft trotzdem). `MainActivity` fragt beim ersten Start einer Führung — nach dem Start, mit kurzer
Begründung, einmal je Gerät (`askNotificationPermission`, Merkhilfe gerätelokal bei den Geheimnissen). Eine Ablehnung
gilt; sind Benachrichtigungen aus, steht im Menü ein Hinweis mit Sprung in die System-Einstellungen.

## Offen / am Gerät zu prüfen

- Wake-Lock und 5-s-Takt sind nicht am Gerät vermessen (Akku, Ansagen in der U-Bahn bei Bildschirm aus).
- Kamera-Rand aus den gemessenen Panels, Platz von Debug- und Kompass-Knopf (Hoch-/Querformat, aufgeklappte Zeitleiste),
  Drehen des Geräts ohne Neustart der Activity und der Wechsel des Standort-Takts auf der laufenden Anmeldung sind
  nur gebaut und per Unit-Test der Rechenregeln geprüft, nicht am Gerät.
- Ziel der Fußroute ist die Haltestellen-Koordinate von MOTIS, nicht ein bestimmter Zugang.
- Für die U-Bahn gibt es keine geschätzte Position auf der Karte.
