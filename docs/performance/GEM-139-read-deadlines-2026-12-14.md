# GEM-139: verwaiste Leseabfragen begrenzen

Am 14. Dezember um 15:28 MEZ liefen acht oeffentliche Listenabfragen aus bereits
beendeten Engine-Prozessen weiter; die aeltesten seit etwa 3,7 Stunden. Eine
weitere Anfrage des aktuellen Prozesses lief spaeter mehr als zwoelf Minuten.
Der bisherige oeffentliche Story-/Explore-Pfad hatte weder JDBC- noch serverseitige
Laufzeitgrenzen. Browserabbruch und Engine-Neustart garantieren somit nicht,
dass PostgreSQL die Arbeit zeitnah beendet.

## Aenderung

Story-Liste, Suche, Detail, Karte und Laender sowie die Explore-Leseaufrufe laufen
in einer eigenen Read-only-Repeatable-Read-Transaktion. Eine private Kopie des
JdbcTemplate setzt JDBC-/Transaktionsdeadlines; unmittelbar nach Beginn wird auf
derselben Verbindung `SET LOCAL statement_timeout` gesetzt. Default:
`stories.query.timeout=PT10S`. Zulassung: groesser null bis 2147483647 Millisekunden.

Der Server begrenzt jedes Statement auch beim Verlust des Clients. Spring/JDBC
begrenzt zusaetzlich das Transaktionsbudget. Es handelt sich nicht um eine
unveraenderliche serverseitige Gesamtfrist ab HTTP-Requestbeginn; insbesondere
Pool-Wartezeit ist nicht enthalten. Commit und Rollback setzen den Serverwert
zurueck. Gemeinsames Hintergrundtemplate und Pool-Defaults werden nicht geaendert.
Die Budgetierung selbst aendert SQL-Ergebnisse, Statuscode-Vertrag und
Retentionsregeln nicht und benoetigt keine Migration. Die gesonderte
[Karten-Vorschau](GEM-139-first-map-previews-2026-12-14.md) im selben Abschluss
ergaenzt einen additiven Antwortvertrag mit Postman-Pruefungen.

Gezielte H2-/PostgreSQL-Regressionspruefungen decken fachliche Queries und den
Lebenszyklus ab. Ein Pool mit nur einer Verbindung und ein zusaetzlicher Test mit
dem produktiven JpaTransactionManager pruefen dieselbe physische Verbindung,
Read-only/Isolation und Ruecksetzung nach Erfolg, SQL-Fehler und Serverabbruch.
Ein Serverlimit von 150 ms greift vor dem JDBC-Limit von einer Sekunde.

## Einmalige Wiederherstellung und Grenzen

Um 15:30 MEZ wurden nur die acht zuvor erfassten verwaisten SELECTs abgebrochen.
PID, Backend-/Query-Start, JDBC-Anwendungsname, Quelladresse und Query-Praefix
wurden unmittelbar davor erneut geprueft. Um 15:38 MEZ wurde die eine weiterhin
laufende oeffentliche SELECT-Anfrage jenseits ihres HTTP-Budgets ebenso gezielt
beendet. Keine Verarbeitung abgebrochen, keine Claims oder Statuszeilen geaendert.
Das ist eine einmalige Entlastung und kein Ersatz fuer die Codekorrektur.

Die Diagnose bestaetigte 103377 aktuelle aktive Lesezertifikate, keine abgelaufenen
Zertifikate und keine aktive Story mit einer Quellinvalidierung. Ein vermuteter
grosser Retentionsfallback wurde deshalb nicht pauschal umgeschrieben. Ein
begrenzter Custom-Plan-Abruf erreichte vor der letzten Entlastung das
Fuenf-Sekunden-Limit; nachher liefen je ein Custom-/Generic-Abruf in 2,959/2,270 s.
Unterschiedliche Snapshots und Cache-/Lastbedingungen: keine Kausalaussage oder
p95. Ein Generic-Plan als alleinige Ursache der Stundenlaeufer ist damit nicht
belegt. Die Deadline begrenzt Ausreisser; sie beweist keine Beschleunigung des
normalen erfolgreichen Abrufs.

Fuenf Engine-Neustarts wurden abgelesen, ihre Ursache ist mit den vorhandenen
Ereignissen nicht gesichert. Verarbeitung 496/498/499 scheiterte laut Stacktraces
an abgelaufenen Publisher-Leases; erhoehte Fristen sind keine Loesung.
Die historische Retentionsrekonstruktion kam mit `8fd6ecc` am 10. Dezember hinzu;
die erste dokumentierte langsame Produktionsprobe stammt vom 11. Dezember,
22:42–22:49 MEZ. Das ist kein Nachweis des exakten Verschlechterungsbeginns.
Die damalige JIT-Diagnose und ihre Grenzen stehen im
[ersten Ladezeitbericht](GEM-139-loading-latency.md).

Rohbelege lokal: `target/gem139-final-2026-12-14/` im Hauptcheckout,
insbesondere `ops-*.json`, `orphan-read-cancellation.json`,
`stalled-read-cancellation.json`, `failure-stacks.json`, `read-coverage.json`,
`dirty-stories.json` und `planning-actual-*.json`. Das sind datierte
Diagnosebelege, keine umfassende Performance-Abnahme.
