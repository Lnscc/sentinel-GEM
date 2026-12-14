# GEM-139: erste Kartenbilder aus der Story-Antwort

Der isolierte Browser-Vergleich vom 14. Dezember zeigt einen Nachteil der
bisherigen Staffelung: Bei identischen simulierten Antwortzeiten erscheint die
erste Story etwas frueher, Kartenbilder warten jedoch laenger auf die Kette
Story-Antwort, Positionen, Metadaten und Bild. Die 160er-Serie wird als
Vor-Korrektur-Nachweis erhalten; sie ist keine erfolgreiche Endabnahme.

## Verhalten und API

Eine Listen-Story enthaelt additiv `mapPreview`, entweder `null` oder ein Objekt
mit `latitude`, `longitude` und `imageUrl`. Koordinaten stammen aus derselben
SQL-Projektion wie die vollstaendige Karte, einschliesslich Ablauf- und
Gueltigkeitsregeln. Es werden keine spaeter rekonstruierten Listenstandorte
als globale Kartenpositionen ausgegeben. Ein gewechselter Ersatzrepraesentant
erhaelt keine Preview. Das Thumbnail ist dieselbe artikelgebundene URL wie bei
`map-markers`, niemals ein ersatzweise heruntergeladenes Originalbild.

Nach der Story-Antwort kann der Client diese ersten Positionen samt Metadaten
anzeigen, waehrend die unveraenderte vollstaendige Kartenanfrage laeuft. Die
Ladeanzeige bleibt sichtbar. Eine vollstaendige leere Positionsantwort oder ein
Fehler der Positionsanfrage beendet die Vorschauphase. Beim spaeteren
Metadatenwechsel bleiben nur bereits gezeigte Bootstrap-Marker mit exakt
weiterhin vorhandenen IDs und Koordinaten erhalten, bis die neue primaere
Metadatenantwort bereit ist. Geaenderte Cluster allein leeren die Karte nicht.
Lade- beziehungsweise Fehleranzeige kennzeichnen diesen Uebergang; eine
Teilvorschau wird nicht als fertiges Endergebnis ausgegeben.
Globale Positionsmenge, Filter, exakte Gesamtzahlen und Seiteninhalt bleiben
erhalten. Der erste kleine Ausschnitt ist ausdruecklich noch keine fertige Karte.

Die Seeds gelten fuer diese Vorschauphase. Vollstaendige Antworten und Refresh
verwenden wieder den normalen Metadatenpfad; Filterwechsel duerfen keine Seeds
des alten Bereichs anzeigen. Marker-/Bildelemente werden bei gleicher Identitaet
und URL weiterverwendet. Drei Vorschauen pro Cluster bleiben erhalten.

Nach einem erfolgreich vollstaendig gelesenen Kartenmodul-Vorabruf kann die
leere Karte bereits waehrend der Listenwartezeit initialisieren. Der Schalter
fuer die Positions-API bleibt davon getrennt: Vor dem Story-Ergebnis startet
keine zusaetzliche Positions-/Metadatenabfrage. Unvollstaendiger Vorabruf wird
weiter bei Story-Responseheadern abgebrochen; Detailstart, Datensparmodus und
Fehlerfallback behalten ihren bisherigen Schutz. Worker-/Style-Netzverkehr und
Main-Thread-Initialisierung koennen jetzt in das Wartefenster fallen; ein
neuer Slow-Link-Vergleich muss moegliche Story-Konkurrenz gesondert beurteilen.

Sind gueltige Vorschauen vorhanden, beginnt der grosse vollstaendige
Positionsabruf erst nach der ersten Source-/Worker-Bereitschaft der Karte.
Die Vorschauen koennen davor bereits als Renderer-Eingabe dienen. Dadurch
konkurriert die Vollantwort nicht mit den fuer das erste Bild benoetigten
Modul-/Workerdateien. Ohne Vorschauen bleibt der bisherige sofortige Abruf
nach dem Story-Ergebnis erhalten. Modul-, Style- und WebGL-Fehler beenden die
Initialisierungsphase sichtbar; Filter und Refresh erhalten keine neue Sperre.

Der Client vertraegt Antworten aelterer Server ohne das optionale Feld. Neue
Server liefern das nullable Feld immer mit. Postman prueft den additiven Vertrag,
Koordinatengrenzen und die Bindung der Thumbnail-URL an die Artikelidentitaet.
Ein internes SQL-Bool fuer den unveraenderten Repraesentanten wird nicht in die
oeffentliche Antwort aufgenommen. Es gibt keine Migration, neue Abhaengigkeit
oder zeitbasierte Ergebniscache-Ebene.

## Verifikation und Abnahmegrenze

Backendregressionen vergleichen Previewposition/-bild mit den bestehenden
Kartenendpunkten und pruefen Ablauf, Vertreterwechsel, NULL/ungueltige
Koordinaten sowie fehlende Bilder. Frontendregressionen halten die vollstaendige
Positionsantwort zurueck: Ein echtes Bild muss bereits davor erscheinen, ohne
Metadaten-GET fuer die vorliegenden IDs. Danach muessen volle, leere und
fehlgeschlagene Antworten korrekt uebernehmen; Filter, Refresh und unveraenderte
Bildelemente werden gesondert geprueft.

Endgueltiger Vergleich mit demselben historischen Stand und unveraenderten
Antwortzeiten sowie Live-Nachweise unter Verarbeitung bleiben eigene
Abnahmeschritte. Die lokale Vor-Korrektur-Serie zeigt nur die Frontendwirkung;
Backendgeschwindigkeit wird darin weder simuliert verbessert noch daraus
abgeleitet. Zwei Sekunden bei 95 Prozent bleiben das vorgeschlagene, noch
zu validierende Ziel und keine nachtraeglich erfundene Ticketpflicht.

## Abgeschlossener Liefervergleich, 14. Dezember

160 gepaarte Navigationen (20 je Version/Geraet/Cachezustand) vergleichen
Baseline `310b871` mit Frontendbaum `c0775a9` bei 1 Mbps und 100 ms.
Historische statische Assets laufen tatsaechlich ueber H1/identity, aktuelle
ueber H2/gzip; API-Fixtures und Antwortwartezeiten bleiben gleich.
Nearest-rank-p95, Sekunden, Desktop/Mobil:

| Phase | Historisch | Aktuell |
|---|---:|---:|
| Story kalt | 16,995 / 17,059 | 3,501 / 3,503 |
| Story warm | 2,390 / 2,384 | 1,803 / 1,808 |
| Kartenbild kalt | 21,810 / 21,823 | 8,051 / 7,985 |
| Kartenbild warm | 4,035 / 3,960 | 1,935 / 1,946 |

Alle primaeren Werte beobachtet, keine Navigations-/JavaScriptfehler,
640/640 API-Antworten 200. Native warme Cachetreffer und unveraenderte Asset-
und Harnesshashes sind belegt. Je 20 Werte ergeben einen empirischen p95,
keinen Populations-p95. Dies ist ein gemeinsamer Frontend-/Lieferpfadgewinn
unter festem Stressprofil, weder ein isolierter H2-/SQL-Effekt noch ein
Produktions-SLO. Der getrennte unbegrenzte Pilot zeigt teils leicht spaetere
Kartenbilder und wird nicht in diese Quantile gemischt.

Alle 80 aktuellen Faelle enthalten beim Vollkartenwechsel ein kurzes Intervall
ohne dekodiertes Kartenbild (Median 125 ms, p95 169 ms, Maximum 176 ms), keines
bleibt offen; Markerrahmen/Platzhalter wurden damit nicht als leer nachgewiesen.
Nicht alle nachrangigen Bilder waren am Beobachtungsende fertig; absichtliche
Fixture-502 und offene Bildrequests erlauben keinen fairen Fehlerratenvergleich.
Produktionsabnahme und echte Bildtransportpruefung bleiben gesondert.
Rohdaten, Hashes, Screenshots und Grenzen liegen im Hauptcheckout unter
`target/gem139-final-2026-12-14/acceptance-delivery-main-report.md` und den
gleichnamigen Summary-/Raw-Artefakten. Negative und ungueltige Piloten bleiben
als solche erhalten.
