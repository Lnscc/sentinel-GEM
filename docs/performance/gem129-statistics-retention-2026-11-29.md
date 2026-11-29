# GEM-129: Statistik und Snapshot-Aufbewahrung

Die Statistik las die Artikelzuordnung fuer jeden unverdichteten Snapshot erneut.
Bei ueberlappenden Snapshots wird nun zuerst die Menge der Eingabe-IDs vereinigt
und anschliessend einmal auf Artikel abgebildet. Versions-, Zeit- und
Archivgrenzen sowie das 45-Sekunden-Gesamtbudget bleiben unveraendert.

Die Aufbewahrung beruecksichtigt jetzt auch alte einzelne FAILED-/DISCARDED-
INCREMENTAL-Laeufe ohne Publish-Commit, sobald eine hoehere Watermark derselben
Version erfolgreich publiziert wurde. Aktuelle Retries, laufende Jobs, gemeinsam
genutzte Snapshots, Backfill, Reprocessing und Freigabebelege bleiben geschuetzt.
Teilarchive werden zuerst abgeschlossen; danach haben erfolgreiche Publikationen
Vorrang. Bereits begonnene Archive werden nicht erneut als Retry verwendet.

Die Batch-Loeschung adressiert ausgewaehlte Tupel innerhalb desselben Statements
per `ctid`. Damit entfaellt der erneute Scan des gesamten verbleibenden
Snapshot-Heaps je Batch. Auswahlfilter, Trigger, Fremdschluessel, Versions-Lock,
2-/5-Sekunden-Limits bleiben wirksam. Das Transaktionsquantum betraegt
5.000 Zeilen. Die folgenden Schemamessungen verwenden 16 Batches je Poll,
also maximal 80.000 Zeilen je Tabelle und Poll. Fuer mehr Aufholreserve gilt
inzwischen ein Standard von 32 Batches, also 160.000 Zeilen. Keine dieser
Obergrenzen verspricht eine feste Zahl von Polls je Publikationsintervall.

## Isolierte Statistik- und Archivmessung

Synthetische PostgreSQL-17.12-Datenbank mit 26,85 Millionen breiten Mitgliedern,
zehn neuen ueberlappenden Live-Snapshots und archivierter Historie. Java wurde auf
1,25 CPU / 2.048 MiB mit 1.536 MiB Heap, PostgreSQL auf 0,75 CPU / 1.152 MiB
begrenzt; kein zusaetzlicher Containerswap.

Alle Counter-Laeufe lieferten exakt 228.064 verarbeitete Artikel:

| Counter | Laufzeiten in Sekunden |
|---|---|
| Vorher | 8,640 / 6,296 |
| Vereinigung vor Artikelzuordnung | 6,330 / 4,828 / 4,665 |
| Zusaetzlich Index V40 | 6,122 / 4,893 |

Der Index liefert hier keinen zusaetzlichen Statistikgewinn ausserhalb des
Messrauschens. Bei der vollstaendigen Archivvorbereitung mit 223.564 Artikeln
und 725 geprueften Paarbelegen sinken die Inputzugriffe dagegen von 12.403 auf
860 Bloecke, ohne Heap-Fetches. Die Laufzeit sinkt von 211–219 auf 125–147 ms.
Ein separater Lauf mit dem regulaeren Zwei-Sekunden-Limit benoetigt 125 ms;
das entsprechende FAILED-Archiv 105 ms. V40 ergaenzt dafuer ausschliesslich
einen PostgreSQL-Index auf `story_article_inputs (id) INCLUDE (article_id)`.

Diese Messung reproduziert den vollstaendigen Live-Timeout nicht. Die lokale
FAILED-Historie ist UNLOGGED, der Inputheap umfasst 168 statt 145 MB, und
Payload-TOAST-Inhalte fehlen. Die echte Health-View ist vorhanden, verwendet
lokal jedoch einen anderen Plan, der die unveraenderte 64-MiB-Shared-Memory-
Grenze ueberschreitet. Der komplette lokale HTTP-Vergleich ist dadurch blockiert;
die Counterwerte sind keine zugesicherten API-Antwortzeiten. Der vollstaendige
Endpunkt muss nach dem Deployment unter realer Last erneut geprueft werden.

Die Aufbewahrung gibt geloeschte Seiten zur Wiederverwendung nach normalem
VACUUM frei. Sie verkleinert bestehende Tabellen- und Indexdateien nicht sofort.
Ein physisches Groessenplateau ist durch die Counter-/Archivmessung nicht belegt.
Grundlagen: [PostgreSQL 17: Routine Vacuuming](https://www.postgresql.org/docs/17/routine-vacuuming.html).

## Bereinigung im vollstaendigen Schema

Der bestehende opt-in `StorySnapshotRetentionScalePostgresIT` wurde mit
223.564 Ausgangseingaben und acht echten inkrementellen Publikationen ausgefuehrt.
PostgreSQL war auf 0,75 CPU / 1.152 MiB ohne zusaetzlichen Swap begrenzt.
Die Test-JVM lief auf dem Host mit 1.536 MiB Heap und ActiveProcessorCount=2;
das ist kein CPU- oder Gesamt-RAM-Cgroup-Limit fuer Java.

Mit 10.000 Zeilen je Batch trat trotz gezielter Tupelloeschung im zweiten
Bereinigungszyklus ein Zwei-Sekunden-Timeout innerhalb einer echten
Fremdschluesselpruefung auf. Der Batch wurde korrekt zurueckgerollt.

Mit 5.000 Zeilen je Batch bestanden alle acht Publikationen und fuenf
vollstaendigen historischen Verdichtungen. Jede benoetigte 45 erfolgreiche
Batches, entsprechend drei simulierten 16er-Polls. Der groesste Batch dauerte
1.680 ms einschliesslich Transaktion und Commit, die groesste Archivvorbereitung
316 ms. Alle 878 parallelen API-Proben lieferten HTTP 200. Nach jedem Zyklus
blieb kein bereinigungsfaehiger Rueckstand; exakte Statistikmengen, aktuelle
Mitgliedschaften und geschuetzte Evidenz blieben erhalten. Endbestand:
902.452 Mitglieder, 8.051 Paarbelege, fuenf abgeschlossene Archive.

Die lokale A/B-Loeschprobe liefert keinen belastbaren Geschwindigkeitsgewinn
ausserhalb des Messrauschens. Sie verwendet einen anderen Ausgangsplan als die
live beobachtete Hash-Semi-Join-Variante. Die gezielte Tupelloeschung vermeidet
dort den zusaetzlichen vollstaendigen Target-Scan; sie ersetzt keine ausreichend
kleinen Transaktionen fuer die unveraenderten Fremdschluesselpruefungen.

Diese Fixture erlaubt 1.100 geaenderte Eingaben, damit ihre 1.012 Aenderungen je
Zyklus vollstaendig verarbeitet werden. Das ist eine Retentionspruefung, kein
Nachweis des produktiven 500er-Aenderungslimits oder von dessen Laufzeit.
Das Mindestalter ist null, der Schutz der letzten drei Publikationen bleibt
aktiv. Fuenf Poll-Budgets werden ohne Wartepausen simuliert; die gemeinsame
Schedulerwarteschlange und das reale 30-Minuten-Fenster werden nicht nachgebildet.
Normales VACUUM (ANALYZE) nach jedem Zyklus gehoert zu dieser ersten Messung.

## Automatische Wartung ohne zyklisches manuelles VACUUM

Eine zweite opt-in Ausfuehrung desselben 223k-Tests verzichtet nach der
Ausgangsvorbereitung auf manuelles VACUUM. Ausschliesslich fuer die Membertabelle
gilt `autovacuum_vacuum_scale_factor=0.01`. Die kleine Fixture normalisiert ihre
Loeschschwelle mit einem Test-Threshold von 270.000 auf ungefaehr 280.000 Versionen.
Ein Test-Insertthreshold von 5,5 Millionen verhindert einen verfruehten
insertbedingten Autovacuum in der kleinen Tabelle. Diese beiden Thresholds gelten
nur im isolierten Testschema, nicht in V41. Globale Kostenlimits und echte
Autovacuum-Warteintervalle bleiben erhalten; Inputs-/Analyze-Policies bleiben
unveraendert.

Alle acht Publikationen und fuenf Verdichtungen bestanden mit exakten
Historienmengen und ohne bereinigungsfaehigen Rueckstand. Zwei automatische
Member-Vacuums wurden tatsaechlich abgeschlossen; alle 834 API-Proben lieferten
HTTP 200. Der groesste Batch dauerte 1.509 ms, die groesste Archivvorbereitung
712 ms. Bei 1.796.736 neu eingefuegten Mitgliedern wuchs der Heap um 352.755.712
Byte gegenueber rechnerisch 525.664.254 Byte ohne Wiederverwendung. Damit wurden
164,9 MiB beziehungsweise 32,9 Prozent dieses Copy-Wachstums vermieden.

V41 uebernimmt ausschliesslich den Member-Deletefaktor von einem Prozent.
Die Messung belegt native Wartung und Wiederverwendung unter diesen Bedingungen,
kein physisches Indexplateau. Die kleinere Fixture bildet insbesondere die
Produktions-Indexgroesse und deren Wartungs-I/O nicht identisch ab. Laufzeiten,
Wartungsfortschritt und Netto-Bereinigung muessen daher zusaetzlich live unter
den bestehenden Ressourcenlimits geprueft werden.

Reproduktion aus `engine` gegen die dedizierte lokale pgvector-Testdatenbank:

```powershell
.\mvnw.cmd -B '-Dit.test=StorySnapshotRetentionScalePostgresIT' `
  '-Dit.retention.scale=true' '-Dit.retention.inputs=223564' `
  '-Dit.retention.batch-size=5000' '-Dit.retention.max-batches=16' `
  '-Dit.retention.native-vacuum=true' `
  '-Dit.postgres.jdbc-url=jdbc:postgresql://localhost:55429/gne' `
  '-Dit.postgres.username=gne' '-Dit.postgres.password=gne' `
  '-DargLine=-Xmx1536m -XX:ActiveProcessorCount=2' `
  test-compile failsafe:integration-test failsafe:verify
```

Nur explizit angegebene isolierte Loopback-Ports sind zugelassen; der Test
erstellt und entfernt sein eigenes UUID-Schema. Die JDBC-Zugangsdaten muessen
zur eigenen Wegwerf-Testdatenbank passen. Die JVM in diesem Aufruf hat kein
CPU-Cgroup-Limit. Der Rohbericht liegt unter
`engine/target/gem129-retention-native-223564.json`.

## Reserve im Pollbudget

Die anschliessende Live-Pruefung bestaetigt wieder Nettoabbau der Historie.
Fuer mehr Aufholreserve bei vorhandener Althistorie und wachsenden Vollkopien
steigt die Obergrenze auf 32 unveraendert kleine Batches. Die native Schemamessung fuehrte bereits
45 Batches ohne Wartepausen zwischen den simulierten Polls hintereinander aus;
sie stuetzt den groesseren Burst, ersetzt dessen Live-Nachpruefung aber nicht.
Die maximale Pollzeit steigt von 80 auf 160 Sekunden bei den Standardwerten.
Laengere Polls koennen andere Jobs des gemeinsamen Schedulers verschieben;
massgeblich bleiben tatsaechliche Loeschrate, Neuzugang und API-Antwortzeiten.

## Sichtbarkeit der Artikelzuordnung

Die weitere Live-Nachpruefung ordnete wiederholte Zwei-Sekunden-Abbrueche
eindeutig dem initialen Archiv-INSERT mit Datentraeger-Lesezugriffen zu.
Ein Coveringindex allein verhindert Heap-Zugriffe nicht: PostgreSQL muss bei
nicht als all-visible markierten Seiten weiterhin die Tabellenzeilen pruefen.
[PostgreSQL 17: Index-only Scans](https://www.postgresql.org/docs/17/indexes-index-only-scans.html).

Die Artikel-Inputtabelle hatte trotz erheblicher neuer Inserts ihre normale
Autovacuum-Schwelle noch nicht erreicht. Ein gezielter tabellenlokaler
Insertfaktor von einem Prozent loeste einen nativen Worker aus; der Insertzaehler
wurde zurueckgesetzt und die Sichtbarkeitskarte aktualisiert. Anschliessend
entstanden drei zuvor blockierte Archive natuerlich innerhalb des unveraenderten
Budgets. V42 sichert ausschliesslich diesen Input-Insertfaktor fuer weitere
Deployments. Sie aendert keine Artikeldaten und keine globalen Wartungskosten.

Die zuvor aufgefuehrte native Schemamessung enthaelt diesen spaeteren
Input-Override nicht. Seine Wirkung wird separat unter den echten
Produktionslimits und ueber weitere Publikationsintervalle geprueft; ein erster
Erfolg allein koennte auch durch erwaermte Caches beguenstigt werden.

## Inventory-Abfrage unter regulaerer Verarbeitung

Die abschliessende Live-Probe zeigte trotz erfolgreicher Retention erneut
einen Statistik-503 waehrend eines regulaeren Story-Laufs. Eine nachfolgende
Probe ausserhalb der Publikation war mit HTTP 200 in 22 Sekunden erfolgreich;
ein einzelner schneller Abruf ist daher kein ausreichender Stabilitaetsnachweis.

Der reale Inventory-Plan enthaelt neben den benoetigten Kennzahlen drei
vollstaendige Payload-Zaehlen aus der Health-View, deren Ergebnisse die
Statistik nicht verwendet. Ausserdem liest er Artikel fuer Anzahl und Domains
getrennt. Die Statistik berechnet ihre fuenf Bestandswerte deshalb direkt aus
den Basistabellen: ein gemeinsames Artikelaggregat, drei Domaenenzaehlungen,
die unveraendert exakten Payload-Anti-Joins und ein Filter fuer offene Fehler
der drei unterstuetzten Datasets. Die Health-View bleibt unveraendert.

Ein lesender Live-A/B-Vergleich in derselben Repeatable-Read-Transaktion
ergab identische Werte fuer alle fuenf Kennzahlen. Der bisherige Pfad brauchte
9,513 Sekunden, der direkte Pfad 5,108 Sekunden. Diese Reihenfolge kann den
zweiten Abruf durch Cache-Erwaermung beguenstigen. Ein separater direkter
EXPLAIN-ANALYZE-Lauf brauchte 4,881 Sekunden. Die entfernten Scan-Zweige sind
im Plan nachgewiesen; die weitere Abnahme muss erneut den vollstaendigen
HTTP-Abruf unter gleichzeitigem Story-Lauf pruefen. Das Zeitbudget bleibt
45 Sekunden, die zaehlerische Bedeutung und der REST-Vertrag bleiben gleich.

Die gezielte Regression umfasst 20 erfolgreiche Statistik-Unit-/H2-Tests,
darunter Leer- und Mischdaten gegen die echte V19-View, sowie einen
PostgreSQL-HTTP-Test mit vollstaendigem 24h-Report (HTTP 200 in 6,158 Sekunden).
Die historische Messfixture verwendet nun echte Basistabellen statt eines
vorgegebenen Health-Zaehlwerts. Diese lokale Regression ersetzt weiterhin
keine Live-Messung bei gleichzeitig laufender Publikation.

## I/O-Reserve fuer native Bereinigung

Auch der kleinere Inventory-Pfad erreichte beim ersten parallelen Abruf nach
dem Rollout noch das Gesamtbudget. Weitere vollstaendige Messungen ergaben
HTTP 200 in 23,097 Sekunden waehrend einer Publikation und 23,602 Sekunden
waehrend des Metadatenladens. Der erste Docker-Exec-Sampler hatte eine
24-Sekunden-Luecke und kann diese keinem einzelnen SQL-Statement zuordnen;
die Folgeprofile verwenden eine persistente psql-Sitzung mit Halbsekundentakt.

Waehrend einer spaeteren Snapshot-Kopie und nativer Member-Bereinigung zeigte
vmstat dagegen erneut 84 bis 92 Prozent I/O-Wartezeit. V43 gibt ausschliesslich
dem Member-Autovacuum ein Kostenlimit von 50 und eine Verzoegerung von 10 ms.
Das ist ein natives Kostenbudget, kein garantierter IOPS- oder Bandbreitendeckel.
[PostgreSQL 17: Autovacuum-Kosten](https://www.postgresql.org/docs/17/runtime-config-autovacuum.html).
Der Ein-Prozent-Trigger, die Input-Wartung, die Transaktions-/Statementlimits,
die 32 kleinen Retention-Batches und die Containerbudgets bleiben gleich.

Der alte Worker war beim Setzen bereits beendet; der unmittelbare Rueckgang
der Wartezeit ist daher kein Wirkungsnachweis. Ein nachfolgender Worker begann
um 20:39:10 UTC und beendete sich regulaer um 20:40:35 UTC. Waehrend dieses
Workers lieferte der normale 24h-Report alle 31 Kennzahlen in 20,655 Sekunden;
die anschliessenden vmstat-Stichproben zeigten zwei und fuenf Prozent I/O-Wartezeit.
Der Autovacuum-Zaehler stieg auf 69. Die Member-Heap-/Indexdateien blieben im
beobachteten Fenster stabil; weitere normale Publikationen und physische
Wiederverwendung werden separat beobachtet. Die einzelne erfolgreiche Runde
beweist weder ein allgemeines Latenzmaximum noch ein dauerhaftes Speicherplateau.
