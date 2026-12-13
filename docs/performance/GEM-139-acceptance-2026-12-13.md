# Produktionsabnahme am 13. Dezember 2026

[GEM-139](https://linear.app/sentinel-gem/issue/GEM-139) bleibt offen. Release
`c1bac8fecd62b1106bd5b93c4b1fb78901531ea1` ist unverändert live; sein Quellstand
`ded36910f5b0671fc3435812398bedc332f5577e` ist auch der am 13. Dezember lesend
verifizierte Remote-main. Die heutigen lokalen Korrekturen sind nicht ausgerollt.

## Öffentliche API

Am 13. Dezember, 15:26–15:29 MEZ: 20 serielle GETs je Pfad, wechselnde
Reihenfolge, gzip, 30 Sekunden Timeout. Weitere sechs Prüfungen für identity,
gzip;q=0, leeres Suchergebnis und HTTP 400. Alle 106 Prüfungen bestanden;
keine Fehler oder Timeouts. Zeiten enthalten TLS-/Netzwerkaufbau je curl-Prozess.

| Abruf | Median | Empirischer p95 | Maximum |
| --- | ---: | ---: | ---: |
| Liste, 24 h, limit=100, priority | 1,496 s | 2,154 s | 2,304 s |
| Kartenpositionen, 24 h | 1,675 s | 2,687 s | 2,741 s |
| Länder | 1,495 s | 2,096 s | 2,099 s |
| Textsuche „Ukraine“, gleiche Liste | 1,769 s | 2,260 s | 2,385 s |
| Deutschlandfilter (zusätzliche 20 Proben, Code GM) | 0,826 s | 1,430 s | 2,585 s |

Die Listen enthielten während der Messung 19.975–20.003 Treffer, die Suche 77,
die Karte 6.305–6.317 Positionen. Die ursprüngliche Länderfilterprobe `DE`
lieferte null Treffer und gilt deshalb nur als Leerfall, nicht als repräsentativer
Länderfiltervergleich. Anschließend wurden 20 weitere serielle Proben mit dem
von der API gelieferten Deutschland-Code `GM` erhoben: jeweils 58 Treffer,
keine Fehler. Insgesamt damit 126 erfolgreiche HTTP-Prüfungen.

p95 ist hier der 19. sortierte Wert aus 20 erfolgreichen Proben. Diese kleine
Stichprobe ist keine verlässliche Populationsgrenze. Es gibt keinen gleichzeitig
erhobenen Altstand auf identischen Daten und unter identischer Last; ein
kausaler Vorher-/Nachhergewinn ist damit nicht bewiesen. Die Abrufe wärmen Caches;
reguläre Verarbeitung sowie zeitweise Browserproben liefen parallel.

## Browser

16 gültige Chrome-Navigationen, Desktop 1440×1000 und Mobil-Emulation 390×844,
ohne künstliche Drosselung. Je drei kurze kalte/warme Fälle: Desktop erste
sichtbare Story im Median 1,905/1,829 s, Spannen 1,811–2,054/0,956–2,255 s.
Zwei der sechs Desktopfälle überschreiten zwei Sekunden. Mobil liegt die
Storyliste unter dem initialen Viewport; DOM-Zeiten belegen keine Sichtbarkeit.
Kalter JavaScript-Transfer etwa 490 kB, warm aus Browsercache.

Je ein weiteres längeres Bildfenster: erste sichtbare Kartenbilder Desktop
kalt/warm 4,814/4,042 s, mobil 6,255/4,985 s. Keine JavaScript-Ausnahmen;
gespeicherte API-Antworten HTTP 200. Der Probe erfasst nicht alle Thumbnail-
Statuscodes, daher kein Beleg fehlerfreier Bildquellen.

Im längeren kalten Desktopfall endet das Start-JavaScript nach etwa 728 ms;
die Liste startet bei 801 ms und benötigt weitere 1.222 ms. Danach folgen
Kartenpositionen (1.463 ms) und Marker-Metadaten (1.047 ms), bevor das erste
Kartenbild erscheint. Auch warm bleiben diese API-Wartezeiten wesentlich.
Das ist eine beobachtete Ablaufkette, keine isolierte SQL-Ursachenmessung.

## Verarbeitung und Bereinigung

Gegenüber dem Nachweis vom 12. Dezember, 21:56 MEZ, steigen vollständige
Snapshot-Artikelmengen von 330 auf 407 um 15:24 MEZ und 408 um 15:30 MEZ.
Keine partiellen Mengen oder erfolgreichen Legacy-Snapshots ohne Artikelmenge.
Abgeschlossene Retentionen steigen von 326 auf 403 und dann 404; die eine
um 15:24 laufende Retention ist um 15:30 fertig. Das zeigt Fortschritt über
etwa 17,5 Stunden ohne sichtbaren wachsenden Rückstand an diesen Checkpoints;
Spitzen zwischen den Checkpoints werden nicht ausgeschlossen.

PostgreSQL-Container unverändert, V48.2 aktiv, V49 nicht angewendet, ACTIVE
weiterhin v1.1.0. Lauf 407 veröffentlichte um 15:20:48 MEZ erfolgreich.
84.490 gültige aktive Lesezertifikate, keine offenen Quelleninvalidierungen
in der Startprobe. Dort etwa 559 MiB freier Hostspeicher und erheblicher
I/O-Wartedruck; keine isolierte Kausalitätszuordnung zu einzelnen API-Ausreißern.
Der Schlusscheck um 15:36 MEZ bestätigt Veröffentlichung 408 um 15:33:36,
erfolgreichen Laufabschluss und 84.671 gültige Zertifikate ohne offene
Invalidierungen. Release und PostgreSQL-Container bleiben unverändert.
Um 15:37 MEZ bleiben 408 vollständige Mengen und 404 fertige Retentionen;
eine weitere Retention läuft (405 Archive insgesamt), keine partielle oder
fehlende Legacy-Menge. Das Beobachtungsfenster endet damit während regulärer
weiterer Wartungsarbeit, nicht mit einer behaupteten dauerhaft leeren Warteschlange.

Die Engine hat seit dem Rollout zwei Neustarts, der letzte um 00:29:57 MEZ.
Während der bisherigen heutigen Beobachtung kein weiterer Neustart. Ursache
aus den verfügbaren rotierten Logs und dem leeren zugänglichen Kerneljournal
nicht belegbar; aktuelles OOMKilled=false beweist keine historische OOM-Freiheit.

## Verbleibende Befunde

- Öffentlicher TLS-ALPN-Handshake handelt weiterhin HTTP/1.1 aus. Der deploy-
  Benutzer hat kein passwortloses sudo. HTTP/2 benötigt weiterhin Adminausführung
  des geprüften Helfers aus dem vorherigen Abnahmenachweis.
- Die zusätzliche Bildvorbereitung scheitert regelmäßig im Zwei-Sekunden-Limit
  ihrer Kandidatenabfrage. Zeitlich passende Logs nennen
  `ThumbnailSourceRepository.preparationCandidates` und
  `ThumbnailPreparation.prepare`; ein lesender Abruf mit gleichem Limit scheitert
  ebenfalls. Ein bestehender Cache allein beweist keine erfolgreiche Vorbereitung.
- Die Kandidatenabfrage wurde mit GEM-144, Commit `0830b4c`, am 12. Dezember
  um 20:48 MEZ eingeführt. Das datiert diese konkrete Fehlerquelle, erklärt aber
  nicht die schon zuvor gemeldete allgemeine Verlangsamung.
- Kein vollständiger gemeinsamer Vorher-/Nachher-Lastvergleich und kein
  95%-Browserziel belegt. GEM-139 und die davon abhängige Performance-Abnahme
  bleiben offen.

Lokale Rohbelege und ausführlicher Browserbericht:
`target/gem139-acceptance-2026-12-13/` (`api-current.json`, `browser-summary.md`,
`browser-sample2/3/4.json`, `browser-extended.json`, `maintenance-start/middle.json`,
`server-start.json`, `ops-current.json`, `country-current.json`,
`thumbnail-diagnosis.json`). Diese lokalen
Dateien sind keine im Repository versionierten oder unveränderlichen Artefakte.

## Bildzustände (GEM-147)

Lokal unterscheiden Liste, Details, Einzelmarker und Clusterkarten jetzt
„Bild lädt“ und „Kein Bild verfügbar“. Erfolgreiches Laden entfernt den
Ladezustand; fehlende Quellen, HTTP-Fehler und Dekodierungsfehler beenden ihn
mit einer Ersatzdarstellung. Quellenwechsel werden zurückgesetzt, verspätete
Ereignisse alter Bilder ignoriert. Die bestehenden Bildrahmen bleiben erhalten.

Verifikation des finalen lokalen Stands: 88 Unit-Tests, Produktionsbuild und
zwei Chrome-Browserfälle erfolgreich. Die Browserfälle prüfen verzögerte und
erfolgreiche Bilder, fehlende Quellen, fehlerhafte Detailbilder, Einzelmarker
und Cluster mit gemischten Ergebnissen; Liste und Details behalten ihre
gemessenen Rahmen. Screenshots unter `monitor/test-results/image-states-*`.
Unabhängiges lesendes Code-Review ohne materielle Befunde. Keine Änderung
an REST-Verträgen oder Postman erforderlich. Nicht in Remote-main integriert;
GEM-147 bleibt In Progress.

## Lokale Korrektur der Bildvorbereitung (GEM-144)

Die Kandidatenauswahl begrenzt jetzt die nach bisheriger Priorität sortierten,
bereits bild- und retentiongeprüften Stories je ACTIVE-Version mit LATERAL.
Danach gilt dieselbe globale Sortierung und Gesamtgrenze. Das erhält auch bei
mehreren ACTIVE-Versionen die ursprünglichen Top-N-Ergebnisse. Der bestehende
Index auf Version/Mitgliederzahl kann für die begrenzten Scans genutzt werden;
kein neuer Index, keine Migration und keine Erhöhung des Zwei-Sekunden-Limits.

Drei abwechselnde lesende Alt-/Neuproben teilen denselben Repeatable-Read-
Snapshot und Retention-Stichtag. Die alte vollständige Auswahl läuft dreimal
in das für die Diagnose gesetzte Fünf-Sekunden-Limit; die neue liefert jeweils
100 Kandidaten nach 253,215, 6,279 und 212,501 ms einschließlich JSON-Ausgabe.
Das ist kein API-Latenzwert, Populations-p95 oder Nachweis des späteren
Download-/Schedulerbetriebs. Caches und Hintergrundlast verändern sich weiter.

Da die vollständige Altabfrage abbricht, ist ein direkter Ergebnishashvergleich
dieser Paare nicht verfügbar. Ein zusätzlicher lesender Ein-Statement-Vergleich
setzt der ursprünglichen Abfrage die minimale Mitgliederzahl der neuen Top-100
als Untergrenze (123). Beide Abfragen liefern exakt dieselben 100 vollständigen
Zeilen in derselben Ordnung. Niedrigere Mitgliederzahlen können keine dieser
Top-100 verdrängen; die Untergrenze schließt damit keine möglichen Gewinner aus.
Das prüft die Ergebnisequivalenz, ohne einen erfolgreichen vollständigen Lauf
des alten Plans oder dessen Laufzeit zu behaupten.

15 gezielte Backendtests erfolgreich, keine Fehler oder Auslassungen: vier
bestehende Thumbnail-PostgreSQL-Tests, drei neue Vorbereitungs-PostgreSQL-Tests,
je vier H2-Repository-/Vorbereitungstests. Abgedeckt sind mehrere ACTIVE-
Versionen, Priorität/Zeit/ID-Gleichstände, doppelte GKG-Zeilen, derselbe Vertreter
in mehreren Stories, fehlende/blanke Bilder, supersedierte Stories, Ablaufgrenze
und Limit null. Ein echter lokaler Cache wird ohne Bild-HTTP-Abruf gefüllt;
erneute Vorbereitung lädt dasselbe Bild nicht erneut. Der PostgreSQL-Test
ersetzt den bisherigen H2-Test für die jetzt PostgreSQL-spezifische Abfrage.

Die Tests liefen gegen eine neue lokale PostgreSQL-17-Datenbank und einen
isolierten Quellstand ohne fremde Clustering-Änderungen/V49. Die drei getesteten
Quell-/Testdateien stimmen bytegenau mit dem aktuellen lokalen Stand überein.
Unabhängiges lesendes SQL-/Testreview ohne materielle Befunde.
Die ausschließlich für diese Prüfung erstellte lokale Datenbank wurde danach
gestoppt und entfernt; Produktionsdaten und vorhandene lokale Datenkopien
wurden nicht verändert.

Zusätzliche lokale Belege: `thumbnail-comparison.json`,
`thumbnail-equivalence.json`, `thumbnail-tests-final.log`,
`thumbnail-verification.json`. Die Korrektur ist nicht ausgerollt. Ein Live-Beleg
erfolgreicher zusätzlicher Vorbereitung vor Seitenbesuchen bleibt erforderlich;
GEM-144 bleibt In Progress.
