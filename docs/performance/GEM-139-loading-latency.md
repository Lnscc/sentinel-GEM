# GEM-139: Ladezeiten am 11. Dezember 2026

Lesende Production-Diagnose, ca. 22:42–22:49 MEZ. Keine dauerhafte Serveraenderung.

| Probe | Ergebnis |
|---|---|
| `/api/stories?hours=24&limit=100&sort=priority` | HTTP 200, 7,85 s gesamt, 7,56 s bis erstes Byte, 244.895 Bytes |
| `/api/stories/map-positions?hours=24` | HTTP 200, 2,69 s gesamt, 2,11 s bis erstes Byte, 900.492 Bytes |
| Story-SQL-Diagnose mit JIT | 11,59 s Ausfuehrung, davon 6,93 s JIT-Kompilierung |
| Gleiche SQL-Diagnose mit `SET LOCAL jit=off` | 2,00 s Ausfuehrung |
| Drei echte Kartenbilder, erster Probeabruf | HTTP 200, 0,52–0,89 s, 2.733–6.479 Bytes |
| Dieselben Kartenbilder, wiederholter Abruf | HTTP 200, 0,30–0,31 s |

SQL-Diagnose: `RetainedStorySql.FROM` aus dem aktuellen Quellstand,
ACTIVE v1.1.0, rollierender Sieben-Tage-Cutoff, 24-Stunden-Filter,
Sortierung nach Prioritaet/Zeit/Public-ID, Limit 100 und `COUNT(*) OVER()`.
Die Diagnose selektiert Public-ID, Titel und Mitgliederzahl; sie ist keine
vollstaendige HTTP-Abfrage mit allen Spalten und nachgeladenen Standorten.
Beide EXPLAIN-ANALYZE-Proben liefen in schreibgeschuetzten Transaktionen mit
15 Sekunden Statement-Limit; JIT wurde nur in der zweiten Transaktion deaktiviert.
Cachezustand und normale Hintergrundlast unterscheiden sich zwischen Proben.
Der Vergleich beweist den erheblichen Kompilierungsanteil, keine garantierte
Ende-zu-Ende-Ladezeit nach einem Release.

VPS-Stichprobe: 59 GiB frei, PostgreSQL ca. 76 % CPU und 938 MiB RAM,
Engine ca. 9 % CPU und 555 MiB RAM. Kein Beleg fuer akute volle Platte.

## Vorbereitete Aenderung

- Hikari initialisiert neue Anwendungsverbindungen mit `SET jit = off`.
  Hintergrundjobs nutzen dieselbe Einstellung; ein langfristiger Pipeline-
  Leistungsvergleich ist nicht Teil dieser Stichprobe. Betrieb/Rueckweg siehe
  [Operations](../operations.md#start).
- Fehlgeschlagene Thumbnail-Downloads und Dekodierung werden fuer 30 Sekunden
  je Quelle unterdrueckt, mit maximal 1.024 Eintraegen. Ueberlastungs- und
  lokale Dateifehler bleiben sofort wiederholbar; SSRF- und Ressourcengrenzen
  bleiben bestehen.

Die erste Bildprobe beweist keinen kalten Dateicache. Langsame oder defekte
Bildquellen wurden dabei nicht reproduziert; der Fehlercache ist eine durch
gezielte Tests belegte Entlastung fuer wiederholte Quellfehler. Listen- und
Detailbilder bleiben externe Originale und haengen von deren Servern ab.

## Verifikation und Releasegrenze

36 gezielte Unit-/Controller-/Story-Tests und 12 PostgreSQL-Integrationstests
erfolgreich, keine ausgelassenen Tests. Zusaetzliche Hikari-Probe mit der
tatsaechlichen application.properties: zwei gleichzeitig gehaltene physische
PostgreSQL-Verbindungen melden beide `jit=off`. Unabhaengiger Read-only-Review
ohne Findings. API-Vertraege unveraendert.

Lokale Rohbelege: `target/production-story-explain*.txt`,
`target/gem139-public-images.json`, `target/gem139-tests-retry.log` und
`target/gem139-postgres-tests.log`. Temporaere eigene PostgreSQL-Testinstanz;
keine Produktionsdaten fuer Tests verwendet. Noch kein Commit, Push oder
Deployment; oeffentliche Antwortzeiten nach Release sind noch zu pruefen.

Die vorbereitete weitere SQL-/Komprimierungsoptimierung vom 12. Dezember und
ihre separate Releasegrenze stehen im
[Folgebericht](GEM-139-query-pagination-2026-12-12.md).
