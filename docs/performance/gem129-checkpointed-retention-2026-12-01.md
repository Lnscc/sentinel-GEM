# GEM-129: Fortsetzbare Vorbereitung und exakte Artikelmengen

Die Live-Nachpruefung am 1. Dezember zeigte erneut 503 fuer die Statistik nach
ungefaehr 45 Sekunden. Die Retention hatte seit dem 30. November, 22:57 UTC,
keinen weiteren Snapshot abgeschlossen. Wiederholte Statement-Timeouts rollten
die gesamte Vorbereitung zurueck. Mitgliederheap und Indizes waren seit der
vorherigen Abnahme von etwa 17,8 auf 32,7 GB gewachsen. Ein kurzer erfolgreicher
Test der alten Optimierung hatte diesen spaeteren Rueckstand nicht ausgeschlossen.

## Verhaltensaenderung

V44 speichert exakte, unveraenderliche Roaring64-Artikelmengen unabhaengig vom
Archivmarker. Neue Snapshots erstellen sie in ihrer Freeze-Transaktion;
vorhandene erfolgreiche Snapshots werden in begrenzten Transaktionen nachbereitet.
Die Statistik vereinigt fertige Mengen in 32er-Gruppen. Fehlende Mengen verwenden
weiterhin den exakten Legacy-Pfad; beschaedigte Mengen erzeugen einen Fehler.

V45 speichert die Retentionsvorbereitung separat: Artikelcursor, vollstaendige
ID-Abstaende und paginierte Diagnosepaare. Erst nach vollstaendiger Vorbereitung
entstehen Archivmarker und erste Loeschungen atomar. Ein Timeout verwirft den
aktuellen Batch, erhaelt aber frueher committete Vorbereitung. Ein neuer Versuch
mit anderem Fencing-Token invalidiert die Paarvorbereitung. Die bestehenden
Versionssperren, Schutzregeln und 2-/5-Sekunden-Zeitgrenzen bleiben erhalten.

Dies ist keine Umstellung auf Delta-Snapshots. Die Erstellung voller
Mitgliedskopien und die Notwendigkeit ausreichenden Retentionsdurchsatzes bleiben.

## Native PostgreSQL-Regression

`SnapshotArticleSetPreparationPostgresIT` verwendet ein eigenes, anschliessend
entferntes Schema mit 500.000 Eingaben und 350.000 breiten Mitgliedern; die Haelfte
der Mitglieder hat kein Embedding-Artefakt. Vor den Plaenen erfolgt ANALYZE,
ausdruecklich kein VACUUM. PostgreSQL ist auf 0,75 CPU / 1.152 MiB begrenzt;
JUnit laeuft hier auf dem Host mit 1.536 MiB Heap, ohne Engine-CPU-Cgroup.

Eine MATERIALIZED-5k-Seite mit anschliessendem normalem Join begrenzte den
Inputzugriff nicht: ein Merge-Join las bei Cursor 300.000 insgesamt 305.000 Inputs
in 79,2 ms. Der verwendete LATERAL-Lookup mit OFFSET 0 erzwingt abhaengige
Indexprobes. Der native Regressionstest prueft den tatsaechlichen Plan: genau
5.000 Inputzeilen, gemessen 5,427 ms einschliesslich notwendiger Heapzugriffe.

Alle elf gezielten Tests bestanden: vier native Faelle, vier Builder-/Codecfaelle
und drei Zaehlerfaelle. Geprueft werden Rollback und Wiederaufnahme ab einem
committeten Cursor, vollstaendige Artikelgleichheit einschliesslich Pending-Inputs
und signierter/sparsamer BIGINT-IDs, Datenbankschutz fertiger Mengen gegen UPDATE
und DELETE sowie die Autoritaet teilweise geloeschter Altarchive. Der gemessene
Wiederaufnahmeabschnitt ab der ersten fertigen 5k-Seite einschliesslich
Referenzpruefung und Deltaexport dauerte 1.953 ms; dies ist keine End-to-End-Zeit
der Fixture oder Produktionsabnahme.

## Zusaetzlicher Shared-Memory-Befund

Die Vollbericht-Fixture mit 600.000 Events, 1.500.000 Mentions und 600.000 GKG-
Datensaetzen sowie jeweils zugehoerigen Payloads fand einen weiteren Fehler.
Trotz vorhandener Primaerindizes und VACUUM ANALYZE scheiterte die kombinierte
Bestandsabfrage reproduzierbar an `could not resize shared memory segment`.
Ein erster 24h-Bericht hatte noch in 4.087 ms mit HTTP 200 geantwortet; folgende
Berichte scheiterten bereits nach wenigen Sekunden, nicht am 45s-Zeitbudget.
PostgreSQL hatte unveraendert einen 64-MiB-Shared-Memory-Bereich.

Die drei exakten Pending-Antijoins werden jetzt als getrennte Statements innerhalb
derselben REPEATABLE-READ-Transaktion ausgefuehrt. Dadurch koennen ihre parallelen
Hashstrukturen zwischen den Statements freigegeben werden. Es gibt weder eine
Ressourcenerhoehung noch eine Aenderung der Praedikate oder des Gesamtbudgets.
Die neun Statistik-Servicefaelle einschliesslich Abgleich mit der Health-View,
drei Counter- und vier Builderfaelle bestanden danach vollstaendig.

## Vollstaendige Statistik unter Ressourcenlimits

`SnapshotArticleSetScalePostgresIT` fuehrt den Controller einschliesslich aller
Bestands-, Verarbeitungs- und Laufkennzahlen sowie JSON-Antwort aus. Java/Maven
und Test teilen sich einen Container mit 1,25 CPU / 2.048 MiB, 1.536 MiB Heap und
ohne zusaetzlichen Containerswap. PostgreSQL hat 0,75 CPU / 1.152 MiB und weiterhin
64 MiB Shared Memory. Ein JVM-Fork ist deaktiviert, damit Maven und Tests zusammen
innerhalb desselben Budgets bleiben.

Die Fixture enthaelt 500.000 Artikel, 100.000 Stories, 500.000 aktuelle
Mitgliedschaften, 2,7 Millionen Signale samt Payloads und 3.720 erfolgreiche
Snapshots ueber 31 Tage. Die neuen Snapshots wechseln zwischen 120 unterschiedlichen
exakten Mengen mit 350.000 Artikeln; der letzte hat 500.000. Die gemeinsamen IDs
sind absichtlich nicht zusammenhaengend. Zusammen mit vorbereiteten Altarchiven
umfassen die serialisierten Mengen 183.167.622 BYTEA-Nutzbytes vor zusaetzlicher
PostgreSQL-Kompression. Ein paralleler synthetischer
Schreiber aktualisiert 1.000 Stories alle 250 ms.

| Bericht | Exakte verarbeitete Artikel | HTTP | Laufzeit |
|---|---:|---|---:|
| 24 Stunden | 500.000 | 200 | 3.586 ms |
| 31 Tage | 500.001 | 200 | 2.370 ms |
| 24 Stunden erneut | 500.000 | 200 | 1.886 ms |

Der zusaetzliche Artikel 900.000 im 31-Tage-Bericht stammt aus einem Altarchiv.
Waehrend aller drei Berichte sind Member- und Archivtabellen exklusiv gesperrt.
Damit ist belegt, dass vollstaendig vorbereitete Berichte diese Tabellen nicht
mehr lesen. Dies ist ein MockMvc-Test mit realem PostgreSQL, kein Netzwerk- oder
vollstaendiger Produktionslasttest. Er materialisiert nicht 1,3 Milliarden rohe
Snapshot-Mitglieder und belegt weder deren physischen Speicherbedarf noch den
Retentionsdurchsatz. Wiederholte echte Publikationen und Live-Beobachtung sind
deshalb eine separate Abnahme.

Die Ergebnisse der wiederholten Publikations-/Speicherpruefung und der folgenden
Live-Abnahme werden mit CI- und Commitnachweis in
[GEM-129](https://linear.app/sentinel-gem/issue/GEM-129/live-datenabruf-und-story-verarbeitung-nach-heap-absturzen)
dokumentiert. Ein bestandener Statistiktest allein schliesst dieses Ticket nicht.

## Begrenzung der Member-Loeschstatements

Die separate 350k-Pruefung erreichte sieben Publikationen und drei fertige
Archive; Vorbereitung benoetigte jeweils fuenf Calls, maximal 97 ms. Spaeter
ueberschritt ein 5.000er-Member-DELETE das 2s-Statementbudget waehrend nativer
Wartung. Ein zweiter Lauf mit korrektem Yield und echten 60s-Pausen scheiterte
ebenfalls: nach 345.000 committeten Memberloeschungen blieb der letzte Block
offen. PostgreSQL nannte jeweils die zeilenweise Fremdschluesselpruefung gegen
`story_pair_decisions(snapshot_id, left_article_input_id)` als SQL-Kontext.
1.971 API-Proben dieses Laufs lieferten dennoch saemtlich HTTP 200.

Die Member-Loeschung verwendet deshalb maximal 1.000 Zeilen je Statement und
aggregiert weiterhin hoechstens 5.000 innerhalb derselben 5s-Transaktion. Alle
Schutzpraedikate und das 32er-Pollbudget bleiben erhalten. Eine native Regression
erzwingt einen Fehler im zweiten Teilstatement: vorheriger Teil und Archivmarker
rollen vollstaendig zurueck, frueher committete Vorbereitung bleibt erhalten.
Der Retry loescht 5.000 und anschliessend sieben Zeilen; fremde geschuetzte
Snapshotmitglieder bleiben unveraendert. Fuenf gezielte native Faelle bestanden.
Die vollstaendige Lastabnahme dieses Schritts wird gesondert in GEM-129 belegt.

Die Speicherfixture beschleunigt Altersfreigaben auf null und simuliert normale
Pollpausen. Nur nach Yield wartet sie tatsaechlich 60 Sekunden. Ihre nativen
Wartungs-Overrides verwenden historisch 270.000 als absolute Loeschschwelle und
5.500.000 als Insertschwelle. Das bildet die aktuelle, geschaetzt 55 Millionen
Zeilen grosse Live-Historie und deren Wartungsdauer nicht vollstaendig nach;
groessere Indizes und der reale Scheduler bleiben Grenzen dieser Fixture.

## Live-Gegenbefund: gemeinsamer Scheduler

Der erste v10-Lauf nach dem Rollout publizierte 360.321 Metadatenmitglieder und
500 Aenderungen in 553 Sekunden ohne OOM oder Neustart. Im anschliessenden
Fuenf-Minuten-Fenster kam die Wartung jedoch nur zu einem Poll mit 32
Vorbereitungsseiten; die separate Nachbereitung erreichte nur wenige Seiten.
Zwischen 21:26:54 und 21:30 UTC gab es trotz fehlendem sichtbaren RUNNING-Lauf
keinen weiteren Wartungspoll und keinen SQL-Yield. Die Statistik hatte weiterhin
107 von 108 erfolgreichen 24h-Snapshots im Legacy-Pfad und lief erneut in 45s.
Eine Freeze-Transaktion vor der Run-Anlage wurde gesondert ueber ihren
Versions-Lock und das aktive Member-INSERT erkannt; sie ist kein Schedulerfehler.

Die Wartung teilte sich den einzigen Standardscheduler mit lang laufenden
Import-, Embedding- und Story-Aufgaben. Ihre konfigurierten kurzen Pollintervalle
konnten deshalb nicht als verfuegbare Arbeitszeit angesetzt werden. Ein eigener
einzelner Wartungsthread fuehrt jetzt nur Retention und Artikelmengen-Nachbereitung
aus. `@Bean(defaultCandidate=false)` erhaelt Boots bisherigen Standardscheduler;
beide Wartungsjobs verwenden einen ausdruecklichen Schedulerqualifier.
Versionssperren, 1s-/2s-/5s-Grenzen und 32er-Pollbudget bleiben unveraendert.

Ein echter Scheduling-Test mit Boot-Autokonfiguration blockiert den
Standardscheduler per Latch. Der qualifizierte Wartungstask laeuft parallel,
waehrend ein zweiter normaler Task erst nach Freigabe auf demselben Standardthread
ausgefuehrt wird. Beide Scheduler haben genau einen Thread. Der gezielte Test ist
gruen; reale Datenbank-I/O-Konkurrenz und der Nettoabbau werden separat live
abgenommen. Die SQL-/Archivschutzlogik wurde fuer diesen Folgefix nicht geaendert.

## 3. Dezember: exakte Zaehlung aktueller Artikelmitgliedschaften

`assignedArticles` verwendet bei unveraendertem Join und Filter jetzt `COUNT(*)`.
`uq_story_memberships_current` erlaubt je Version und `current_marker = 1` nur
eine Mitgliedschaft pro Artikelreferenz. Artikel-ID und Referenz sind `NOT NULL`
und ueber einen zusammengesetzten Fremdschluessel an `articles(id, url_hash)`
gebunden. Der Artikelprimaerschluessel ordnet jeder ID genau eine Referenz zu;
der Stories-Primaerschluessel verhindert eine Vervielfachung im Join. Damit ist
die bisherige DISTINCT-Zaehhlung exakt gleichwertig. Diese Constraints und ihre
Validierung wurden auch in der Live-Datenbank geprueft.

Ein einmaliges `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` fuer Version 4 lief am
3. Dezember von 22:43:18 bis 22:43:21 UTC mit einem Sessionlimit von 15 Sekunden.
Es ueberlappte mit dem seit 22:42:36 UTC laufenden GKG-Vacuum; CPU-/RAM-Grenzen
blieben unveraendert. PostgreSQL meldete 2.459905 Sekunden Ausfuehrungszeit,
54.558 ms Planung und keinen Timeout oder Shared-Memory-Fehler. Der Parallel
Hash Join verwendete zwei Worker, einen Batch und 10.912 kB Hashspeicher.
Die Join-Ausgabe betrug im Plan gerundet 141.502 Zeilen je drei
Loops; der exakte skalare COUNT-Wert wird von EXPLAIN nicht ausgegeben.
Die Abfrage las 29.234 Shared-Bloecke bei 125 Treffern und meldete 6.328 dirty
sowie 3.178 geschriebene Bloecke.

Der bisherige Plain-Plan verwendete einen Nested Loop ueber den Artikelindex
aktueller Mitgliedschaften mit Versionsfilter und einzelnen Stories-Zugriffen.
Der neue Plan verwendet sequentielle Scans, Parallel Hash Join und partielle
Aggregation; seine geschaetzten Gesamtkosten sanken von 88.217 auf 35.743.
Die alte Abfrage wurde unter Live-Last nicht erneut ausgefuehrt. Dieser einzelne
Abfragebeleg beweist weder einen bestandenen vollstaendigen Statistikabruf noch
eine generelle Laufzeitgarantie unter anderer Last.

## 3. Dezember: exakte Domainzaehlung mit Indexspruengen

Der kombinierte Artikelbestand und `COUNT(DISTINCT domain)` zwang die
Bestandsabfrage zum vollstaendigen Domainindex-Durchlauf. Der Artikelbestand
wird deshalb ohne DISTINCT gezaehlt; eine getrennte rekursive MIN-Abfrage
bestimmt die Quellen innerhalb derselben REPEATABLE-READ-Transaktion und des
unveraenderten Requestbudgets. Nach dem kleinsten Domainwert sucht sie jeweils
den kleinsten strikt groesseren Wert im vorhandenen `idx_articles_domain`.
Der abschliessende NULL-Marker wird nicht gezaehlt. Leere Tabellen und nur NULL
ergeben null Quellen; Leerstrings werden gezaehlt. MIN, Vergleich und DISTINCT
verwenden dieselbe Spaltencollation; live ist sie deterministisch, die Spalte
NOT NULL. Die Regression prueft zusaetzlich NULL, Leerstrings, nicht-ASCII-Werte
und Duplikate gegen eine unabhaengige COUNT-DISTINCT-Referenz.

Am 3. Dezember von 23:19:25 bis 23:19:33 UTC wurden beide isolierten Varianten
je einmal mit `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` unter derselben lesenden
REPEATABLE-READ-Transaktion und je 15 Sekunden Statementlimit gemessen:

| Messwert | COUNT(DISTINCT domain) | Rekursive MIN-Abfrage |
| --- | ---: | ---: |
| Ausfuehrung | 8.011733 s | 0.136136 s |
| Heap Fetches | 282.418 | 876 |
| Shared Hits | 251.108 | 30.285 |
| Shared Reads | 12.831 | 98 |

Die alte Variante las 739.962 Indexzeilen; die Rekursion erzeugte 9.530 Zeilen,
also 9.529 Domains plus NULL-Endmarker. Beide Messungen blieben im Limit.
Die alte Variante lief zuerst und waermte den Cache fuer die neue: Der reine
Laufzeitquotient ist deshalb kein isolierter Kaltcache-Vergleich. Das Ueberspringen
gleicher Indexwerte und die geringere Zahl von Heap Fetches sind im Plan belegt.
Ein exakter skalarer COUNT wird von EXPLAIN nicht ausgegeben; die Gleichwertigkeit
folgt aus der Abfragesemantik. Dieser Einzelabfragebeleg ersetzt weiterhin keine
vollstaendige Live-Abnahme der Statistik-API unter normaler Pipeline und Wartung.
