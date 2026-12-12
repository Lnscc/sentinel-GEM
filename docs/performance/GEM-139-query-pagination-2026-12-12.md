# GEM-139: Seitenauswahl und API-Komprimierung

Vorbereitete Folgeoptimierung vom 12. Dezember 2026; noch nicht ausgeliefert.
Der bereits laufende JIT-Fix bleibt erhalten. Ausgangsbasis: `4ab0206`.

## Verhalten

Die Story-Liste bestimmt ohne Textsuche zuerst die sichtbaren IDs und die
exakte Gesamtzahl. Nur die angeforderte Seite erhaelt anschliessend die
vollstaendige Vertreterprojektion. Beides geschieht in einem SQL-Statement
mit demselben Cutoff und Datenbank-Snapshot. Die anschliessende bestehende
Standort-Batchabfrage bleibt erhalten.

Kartenpositionen und Laenderlisten verwenden dieselbe schlanke Projektion:
Aktuelle Mitgliedschaften mit aufbewahrtem Artikel sichern die Sichtbarkeit.
Bei abgelaufenen Mitgliedern werden Zeit, Prioritaet und Mitgliederzahl wie
bisher neu berechnet und veraltete gespeicherte Standorte ausgeblendet.
Vertreteraufloesung, exakte Gesamtzahlen, Filter und stabile Sortierung bleiben
erhalten. Nicht leere Textsuche verwendet weiterhin die bisherige vollstaendige
Projektion, damit auch Ersatzueberschriften und Ersatzdomains korrekt filtern.
Keine Cache-Verzoegerung oder Aenderung des JSON-Vertrags. Die weiter unten
beschriebene additive Indexmigration unterstuetzt diese Abfragen.

Der Monitor-nginx komprimiert ausgehandeltes API-JSON mit gzip. Direkte
Engine-Antworten bleiben unkomprimiert. Konfiguration und Rueckweg stehen in
[Operations](../operations.md#api-komprimierung).

## Lesender SQL-Vergleich auf dem VPS

Vier serielle Wiederholungen pro Abfrage auf demselben
`REPEATABLE READ READ ONLY`-Snapshot, `jit=off`, 15 Sekunden Statementlimit,
wechselnde Reihenfolge von Ausgangsbasis und Kandidat. Normale Hintergrundlast
blieb aktiv. Verglichen wurden 24 Stunden, Prioritaet absteigend, LIMIT 100
sowie alle Kartenpositionen fuer 24 Stunden.

| Hauptabfrage | Median vorher | Median Kandidat | Kuerzer |
|---|---:|---:|---:|
| Story-Liste | 1.375 ms | 836 ms | 39,2 % |
| Kartenpositionen | 1.320 ms | 681 ms | 48,4 % |

Die geordneten Ergebnis-Hashes sind jeweils identisch: 100 Listeneintraege
einschliesslich Gesamtzahl und Vertreterdaten sowie 9.053 Kartenpositionen.
[Messwerte und Quellhashes](GEM-139-query-pagination-2026-12-12.json).

Gemessen wurde SQL einschliesslich JSON-Aggregation/Hashbildung zur
Ergebnispruefung, ohne HTTP, Listennachladen der Standorte oder Browser.
Der erste Baseline-Abruf ist deutlich langsamer; nach Ausschluss des ersten
Durchgangs betragen die Medianverbesserungen noch rund 28 % fuer die Liste
und 12 % fuer die Karte. Hintergrundlast und gemeinsame Caches verursachen
Streuung; die Werte sind keine garantierten oeffentlichen Ladezeiten. Fuer
Textsuche und Laenderlisten wurde kein eigener Leistungsgewinn gemessen.

Die API war bei der vorherigen Diagnose unkomprimiert: rund 287 KB Liste und
763 KB Karte. Eine reine gzip-Groessenschaetzung ergab 85 % bzw. 67 % weniger
Bytes; ein Ende-zu-Ende-Nachweis des neuen HTTP-Pfads steht bis zum Release aus.

## Verifikation und Releasegrenze

Die erste Verbesserung reicht als Nachweis fuer kurze Produktionsladezeiten
nicht aus. Die [weitere I/O-Diagnose und lokalen Indexmessungen](#io-diagnose-und-abdeckende-leseindizes)
unten ergaenzen diese vorbereitete Aenderung.

- 33 Query-/Controller-Tests und 9 echte PostgreSQL-Integrationstests bestanden,
  keine ausgelassen. Isolierter lokaler PostgreSQL-Container, keine Produktions-
  daten fuer Testfixtures. Regressionen fuer ungueltige/fehlende/nicht aktuelle
  Vertreter, Ersatzartikel, Ablauf, Prioritaet, Kartenfilter und leere Folgeseiten.
- 10 echte nginx-HTTP-Faelle ueber `python scripts/test_api_compression.py`:
  gzip auch hinter Proxy, identity, gzip;q=0, leere Antworten und HTTP 400.
  Postman-JSON validiert; bestehende Status-/JSON-Pruefungen um Encoding ergaenzt.
- Unabhaengiger lokaler Agentenreview des finalen SQL-Diffs ohne Findings.
- Keine Commits, Pushes, Integration oder Produktionsaenderung. GEM-139 bleibt
  bis zur verifizierten Integration in main In Progress. Nach einem Release
  oeffentliche Antwortzeiten, Komprimierung und Hintergrundpipeline erneut pruefen.

Lokale Rohbelege: `target/gem139-final-query-comparison.txt`,
`target/gem139-latency-verification-final.log`; historische Diagnose unter
[Ladezeiten](GEM-139-loading-latency.md).

## I/O-Diagnose und abdeckende Leseindizes

Eine weitere lesende Production-Stichprobe um 14:10 MEZ zeigt bei einer
2.773-ms-Abfrage 1.832 ms Shared-I/O-Lesezeit und 7.304 gelesene Datenbloecke.
PostgreSQL ist auf 0,75 CPU-Kerne begrenzt, die Engine auf 1,25. Der Host zeigt
in dieser Phase hohen I/O-Wartedruck; parallel werden grosse Snapshot- und
Inputbestaende gelesen. Die Blockzaehler beweisen PostgreSQL-Pufferlesevorgaenge,
nicht jeweils einen physischen Plattenzugriff. SQL-Einzelgewinne bei warmen
Caches reichen deshalb nicht als Produktionsabnahme.

Migration `V48_1` ergaenzt drei schmale abdeckende Indizes fuer aktuelle
Mitgliedschaft/Artikel-ID, Artikel-ID/Aufbewahrungsdatum und die schlanke
Story-Auswahl. Sie vermeiden im guenstigen Fall die wiederholten Tabellenzugriffe
fuer diese Daten. Es wird kein zusaetzlicher fachlicher Zustand materialisiert.

Der [reproduzierbare lokale Benchmark](../../scripts/gem139-latency/README.md)
nutzt 60.000 Stories, 160.000 Artikel und 133.000 Mitgliedschaften, 0,75 CPU,
1 GiB Containerlimit, 128 MiB Shared Buffers und 4 MiB Work Memory.
36 EXPLAIN-Messungen pruefen drei Stufen mit jeweils drei Wiederholungen.

| Lokale Stufe | Vorbereitete Listen-SQL, Median | Vorbereitete Karten-SQL, Median |
|---|---:|---:|
| Bisherige Indizes | 330 ms | 99 ms |
| Neue Indizes | 135 ms | 110 ms |
| Danach verteilte Updates ohne manuelles VACUUM | 142 ms | 184 ms |

Die Ergebnis-Hashes sind ueber alle Varianten und Stufen identisch. Im sauberen
Indexzustand waehlt PostgreSQL fuer die drei Auswahlzugriffe Index-Only-Scans
mit null Heap-Fetches. Nach Updates sind erneut rund 13.000 Mitgliedschafts-
und 12.000 Artikel-Heap-Fetches sichtbar; ein Index garantiert keine stets
tabellenfreien Zugriffe. Insbesondere fuer die warme Kartenabfrage ergibt sich
hier kein zusaetzlicher Indexgewinn. Die drei Indizes belegen zusammen
18.006.016 Bytes und wurden lokal in 0,28 s aufgebaut.

[Messwerte, Indexpfade und Quellhashes](GEM-139-read-indexes-2026-12-12.json).
Das synthetische Szenario bildet weder die reale Snapshot-Hintergrundlast noch
Netzwerk und Plattenkonkurrenz nach. Die kurzen lokalen SQL-Zeiten sind **kein
Produktionsnachweis und keine HTTP-Zusage**. Fuer eine ausreichende Abnahme
bleiben wiederholte oeffentliche Messungen waehrend regulaerer Pipeline-Laeufe
nach kontrolliertem Release erforderlich.

`48.1` liegt nach dem aktuell produktiven Schema 48 und vor dem separat
vorbereiteten GEM-140/V49. Falls V49 zuerst integriert oder ausgeliefert wird,
muss diese noch nicht angewendete Migration vor ihrem Release neu eingeordnet
werden. Bestehende oder fremde Migrationen nicht umschreiben. Der reale
Upgradepfad 48 -> 48.1 -> latest sowie die bestehenden Einstiege ab 19/21 sind
geprueft. 33 Unit-/Controller- und 21 PostgreSQL-Integrationstests bestehen
einschliesslich des neuen Migrationstests; dessen erste Katalogassertion wurde
fuer PostgreSQLs gerenderte Casts korrigiert und gezielt erneut bestanden.

Der normale transaktionale Indexaufbau blockiert Tabellenaenderungen waehrend
des Aufbaus; lokale 0,28 s sind keine Obergrenze auf dem VPS. Nach Anwendung
koennen die additiven Indizes bei einem App-Rollback zunaechst bestehen bleiben.
Schemafreigabe, Release und Nachmessung stehen weiterhin aus.
