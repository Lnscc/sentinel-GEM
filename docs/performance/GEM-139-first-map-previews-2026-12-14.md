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
