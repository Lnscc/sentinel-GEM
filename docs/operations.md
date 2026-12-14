# Operations

## Rollierende Sieben-Tage-Aufbewahrung

GEM-131 begrenzt Artikel, Stories und Statistik auf 168 Stunden. Der feste
Artikel-Zeitanker ist `first_seen_at`; Updates verlaengern die Lebensdauer nicht.
Abhaengige Inputs, Embeddings und Belege werden konsistent mitbereinigt.
Quell-, Import- und Laufdaten haben eigene feste urspruengliche Zeitanker.
Abgelaufene Quellmeldungen werden nicht erneut importiert oder verarbeitet.
Eine spaetere neue Quellmeldung mit derselben bereits geloeschten URL ist eine
neue Artikelidentitaet; es wird keine unbegrenzt wachsende URL-Sperrliste gefuehrt.

Der Gesamtbereinigungsjob ist mit `DATA_RETENTION_ENABLED=false` standardmaessig
ausgeschaltet. `DATA_RETENTION_BATCH_SIZE` und `DATA_RETENTION_MAX_BATCHES_PER_RUN`
begrenzen die Arbeit pro Wartungsdurchlauf. `DATA_RETENTION_MEMBER_BATCH_SIZE`
begrenzt die stark vervielfachten Snapshot-Mitgliedschaften separat (Standard: 5.000).
Compose reicht diese vier Variablen aus `.env` an die Engine weiter.
Er nutzt die bestehenden
Versionssperren und gibt laufenden Publikationen Vorrang. Frische Laeufe und
Embedding-Versuche werden kurzzeitig geschuetzt, abgelaufene Leases nicht.
Die kleine Snapshot-Metadatenbereinigung hat ein separates Ein-Sekunden-Budget.
Bei Zeit- oder Locklimit wird sie verschoben; konsistente Artikel- und
Quellbereinigung kann trotzdem committen. `moreWork` kennzeichnet verbleibende Arbeit.
Die bestehende fruehere Snapshot-Verdichtung bleibt notwendig; sieben Tage
Produktbestand bedeuten nicht sieben Tage aller periodischen Vollkopien.
Sie setzt begonnene Vorbereitung fort und waehlt danach chronologisch nach
Snapshot-Erstellzeit, damit neue erfolgreiche Laeufe alte Fehlversuche nicht
verdraengen. `stories.snapshots.article-sets.backfill.enabled` bleibt im Normalbetrieb
aktiv, damit exakte Artikelmengen bereits waehrend der Schonfrist vorbereitet werden.
Auch ein fachlich unveraenderter Fuenf-Minuten-Lauf kann eine neue Vollkopie erzeugen;
der Kapazitaetsnachweis muss deshalb bis zu 288 Zustaende pro Tag beruecksichtigen.

Vor Aktivierung muss die neue Gesamtbereinigung auf einer isolierten Kopie
inklusive mehrerer Zeitfenster und Datenzufluss geprueft werden. Die Migration
baut zusaetzliche Fremdschluessel-Indizes auf und benoetigt Platz sowie ein
Wartungsfenster. Eine fast volle Produktivplatte reicht dafuer nicht aus.
Auch Loeschungen geben Platz zunaechst zur Wiederverwendung frei; physische
Verkleinerung und Erstabbau benoetigen eine gesondert vorbereitete Migration.
Bei grossem Erstabbau auch normale VACUUM-Durchlaeufe einplanen: viele bereits
geloeschte Indexeintraege koennen selbst indizierte Leerheitspruefungen ueber das
Zeitlimit treiben. Ein normales VACUUM entfernt diese Eintraege, ohne eine
vollstaendige Tabellenreorganisation zu verlangen.
Im Live-Betrieb Autovacuum aktiv lassen und seine tatsaechliche Aufholrate
unter der Hintergrundlast pruefen; komprimierte Kopietests mit manuellen
VACUUM-Durchlaeufen ersetzen diesen Nachweis nicht.
Sicherung, Restoreprobe, benoetigte temporaere Reserve und Rueckweg sind vor
einem produktiven Lauf festzuhalten. Die alte gesperrte Datenbank sowie separate
Backups sind kein Ziel des Jobs. Externes Anwendungsarchiv und dauerhafte
historische Verfuegbarkeit sind vorerst nicht Bestandteil.

Der [isolierte Nachweis vom 10. Dezember](performance/seven-day-retention-2026-12-09.json)
enthaelt einen Replay ueber 14 simulierte Tage, native Verdichtung und eine
Kapazitaetsrechnung. Das gemeinsame Wartungsmodell erreicht zeitweise neun
Vollzustaende; sechs sind keine garantierte Platzgrenze. Der Nachweis ersetzt
weder reale VPS-IOPS noch die normale Pipeline- und Vordergrundlastpruefung in
GEM-129. Groesse, Zusatzreserve und der vorbereitete physische Erstabbau sind
deshalb gemeinsam zu bewerten.

## Auslieferung und Komprimierung

Der Monitor-Proxy komprimiert JSON-Antworten unter `/api/` mit gzip, wenn der
Client gzip akzeptiert. Die Mindestgroesse ist 1.024 Bytes bei bekannter
Antwortlaenge; bei Streaming-Antworten kann nginx auch kleinere Antworten
komprimieren. `Vary: Accept-Encoding` trennt die Darstellungen fuer HTTP-Caches.
`identity` und `gzip;q=0` bleiben unkomprimiert. Die Engine liefert bei direktem
Zugriff weiterhin unkomprimiertes JSON; Statuscodes und JSON-Vertraege bleiben
unveraendert. Bilder werden nicht zusaetzlich komprimiert.

`python scripts/test_api_compression.py` prueft das echte nginx-Template in
einem isolierten Docker-Container gegen feste JSON-Antworten, einschliesslich
Proxy-Header, leerer Antwort und HTTP 400. Die Postman-Collection prueft
ausgehandeltes Encoding und den weiterhin dekodierbaren API-Vertrag; fuer den
Compose-Monitor `baseUrl` auf `http://localhost:5173/api` setzen (Vite nutzt
weiterhin den direkten Engine-Proxy).
Die Aenderung wird mit dem Monitor-Image ausgeliefert; Rueckweg ist dessen
vorherige Image-Version.

Statische JavaScript-, CSS-, SVG- und HTML-Dateien werden ebenfalls ausgehandelt
mit gzip ausgeliefert. Bilder bleiben unkomprimiert. Die gleiche lokale Pruefung
deckt statische Dateien, `Via`, `identity` und `gzip;q=0` ab. Der Browser muss HTTP/2
am aeusseren TLS-Proxy aushandeln; eine Aenderung nur im internen HTTP-Monitor
aktiviert HTTP/2 auf der oeffentlichen Verbindung nicht.

`python3 scripts/enable_nginx_http2.py /etc/nginx/sites-enabled/<site>` zeigt auf
dem TLS-Host ausschliesslich den Diff fuer dessen bestehende TLS-Listen-Zeilen.
`--apply` sichert die Datei ausserhalb der nginx-Include-Verzeichnisse, prueft
Module sowie geladene Konfiguration und fuehrt `nginx -t` aus. Erst `--apply --reload`
aktiviert die Aenderung. Zertifikat- und Proxy-Einstellungen bleiben erhalten;
bei Validierungs-/Reloadfehler wird die Datei wiederhergestellt. Den wirklichen
Site-Pfad vorher pruefen; ungewoehnliche mehrzeilige Listen-Direktiven werden
bewusst abgelehnt. `python scripts/test_nginx_http2.py --docker` prueft den Helfer
einschliesslich echter TLS-ALPN-Aushandlung von h2 gegen nginx 1.29.

## Gueltige vorberechnete Story-Werte

V48.2 fuehrt wegwerfbare Lesezertifikate pro Story ein. Nur Stories mit einem
gueltigen aktuellen Vertreter und ausschliesslich aufbewahrten Mitgliedern nutzen
die bereits gespeicherten Werte direkt. Die frueheste `first_seen_at`-Zeit aller
aktuellen Mitglieder begrenzt diese Gueltigkeit bei jedem Abruf. Nicht gueltige
Stories nutzen die exakte bisherige Berechnung; Trefferzahl, Filter, Sortierung,
Pagination und sofortiger Ablauf bleiben erhalten. Dies ist kein zeitgesteuerter
Antwortcache.

Aenderungen an Mitgliedschaften und relevanten Artikelfeldern invalidieren das
Zertifikat in derselben Transaktion. Eine gesperrte, auch ungueltig fortbestehende
Zertifikatszeile koordiniert Erneuerung und konkurrierende Aenderungen. Die
bestehende Quellenwarteschlange schuetzt zusaetzlich parallele Publikationen.
Aktivierung einer Version verwirft deren bisherige Gueltigkeit. Die AFTER-Trigger
nehmen auch bei Promotion zuerst die Quellenwarteschlange und danach
Zertifikatslocks; ihre alphabetische Reihenfolge ist Teil dieses Sperrvertrags.
Die Migration
legt neue Hilfsdaten an; sie schreibt keine bestehenden Story-Zeilen pauschal um.

Vor einem Release Migrationslaufzeit, Zusatzplatz und Publikations-/Importaufwand
der neuen Trigger auf einer isolierten Datenkopie pruefen. Der Rueckweg zur
vorherigen Engine kann die zusaetzlichen Hilfstabellen ungenutzt belassen; bereits
angewendete Flyway-Dateien nicht nachtraeglich umschreiben. V48.2 ist vor der
unabhaengigen, noch nicht ausgelieferten V49 eingeordnet und muss bei veraenderter
Releasereihenfolge vor Anwendung erneut geprueft werden.
Der [lokale Ladezeitnachweis](performance/GEM-139-followup-2026-12-12.md) trennt
Buildgroessen, synthetische SQL-Vergleiche und die noch offene Produktionsabnahme.
## Begrenzte Snapshot-Hintergrundarbeit

Neue Snapshots speichern ihre exakte Artikelmenge aus den bereits kanonisch
geladenen Artikel-IDs in derselben Transaktion. Das erneute Lesen aller gerade
geschriebenen Mitgliedschaften entfaellt. Alte oder unvollstaendige Snapshots
behalten die wiederaufnehmbare Vorbereitung ueber gespeicherte Seitenpositionen.

`stories.snapshots.retention.max-run-time=PT2S` begrenzt einen Wartungslauf zwischen
abgeschlossenen Batches. Ein einzelner Batch behaelt sein Transaktions-/SQL-Limit.
`stories.snapshots.retention.batch-pause=PT0.025S` gibt zwischen Transaktionen ohne
Verbindung oder Versionslock Ressourcen frei. Die Standardpause zwischen Polls
ist `stories.snapshots.retention.poll-interval=PT10S`.
`stories.snapshots.article-sets.backfill.max-pages-per-run=2` begrenzt die separate
Legacy-Vorbereitung auf zwei Seiten je Poll; bestehende Checkpoints und Zeitlimits
bleiben erhalten. Unter realer Verarbeitung sowohl API-p95 als auch dauerhaften
Bereinigungsrueckstand beobachten; kurze lokale Abfragen allein belegen keine
ausreichende Produktionskapazitaet.

## Start

Oeffentliche Story-/Explore-Leseaufrufe verwenden eine eigene Read-only-Transaktion
mit Repeatable Read. `stories.query.timeout` begrenzt sie standardmaessig auf
zehn Sekunden per Spring/JDBC; PostgreSQL erhaelt zusaetzlich ein transaktionslokales
`statement_timeout`. Damit endet ein bereits gestartetes SQL-Statement auch,
wenn der aufrufende Engine-Prozess waehrenddessen verschwindet. Serverwerte
werden nach Commit oder Rollback zurueckgesetzt; Hintergrundjobs behalten ihre
eigenen Budgets. Die Wartezeit auf eine freie Poolverbindung ist nicht Teil dieses
Limits. Details und Nachweisgrenzen: [Read-Deadlines](performance/GEM-139-read-deadlines-2026-12-14.md).

Die Engine setzt bei jeder neuen Hikari-Datenbankverbindung `SET jit = off`.
Die Retention-Projektion der Story-Abfragen kann sonst mehrere Sekunden allein
mit PostgreSQL-JIT-Kompilierung verbringen, auch bei kleinen Ergebnisseiten.
Dies gilt nur fuer Anwendungsverbindungen, einschliesslich Hintergrundjobs,
nicht fuer den gesamten PostgreSQL-Server. Eine Konfigurationsaenderung greift
erst mit neuen Verbindungen; beim Release die Engine neu starten und danach
Story-Antwortzeiten sowie regulaere Pipeline-Laeufe kontrollieren.
Rueckweg: `SPRING_DATASOURCE_HIKARI_CONNECTION_INIT_SQL=SET jit = on` und
Engine-Neustart. Messung und Grenzen: [GEM-139](performance/GEM-139-loading-latency.md).

```powershell
docker compose up -d
cd engine
.\mvnw.cmd spring-boot:run
```

Der Import startet nach `gdelt.ingestion.initial-delay` und laeuft danach alle
`gdelt.ingestion.poll-interval`.

`stories.visible-version` steuert sowohl die Story-API als auch die Embedding-Jobs
und muss zur `ACTIVE`-Version in `story_clustering_versions` passen. Nach einer
Promotion die Konfiguration aktualisieren und die Engine neu starten. Zur
Abschlusspruefung die API-Antwort der freigegebenen Version zuordnen und einen
neu importierten Artikel bis zur sichtbaren Story im aktuellen Zeitfenster verfolgen;
eine nicht leere Antwort mit alten Stories reicht nicht aus.

Fehlgeschlagene Zeitfenster werden bei spaeteren Polls erneut versucht. Die Anzahl wird ueber
`gdelt.ingestion.max-failed-windows-per-poll` begrenzt.

## VPS-Deployment

Ein Push auf den Branch `deploy` startet die CI. Nach grünen Tests und
Vertragsprüfungen baut GitHub die Release-Images und überträgt sie per SSH.
Der VPS prüft den Commit gegen den aktuellen Branch, startet Compose mit
`compose.vps.yaml` und prüft Monitor und API. Die GitHub-Umgebung `vps`
enthält die SSH-Secrets und ist auf den Branch `deploy` beschränkt.

Der Deploy-Benutzer hält `.env` im Verzeichnis `~/sentinel-gem-vps`.
Der Monitor ist auf den lokalen Ports 4000 und 3000 für den Host-Proxy
erreichbar. PostgreSQL und die Engine bleiben im Compose-Netzwerk.

### Speicherbelegung

Release-Images werden in der CI gebaut. Vor jeder Übertragung räumt Docker
ungenutzte Sentinel-GEM-Release-Images auf und prüft, ob mindestens 10 GiB
frei sind. Images laufender und gestoppter Container bleiben erhalten. Die
lokalen Container-Logs sind auf drei Dateien zu je 10 MB pro Container begrenzt.

Bei 80 % Plattenbelegung `df -h /` und `docker system df -v` prüfen.
Die Datenbankgröße separat verfolgen, denn die Payload-Retention weiter
unten begrenzt weder normalisierte Daten noch Fehlerhistorie.

```bash
cd ~/sentinel-gem-vps
DEPLOY_SHA=$(git rev-parse HEAD) docker compose -f compose.yaml -f compose.vps.yaml \
  exec postgres psql -U gne -d gne -c "SELECT pg_size_pretty(pg_database_size(current_database()));"
```

Das systemd-Journal lässt sich auf dem Host über `SystemMaxUse=512M`
in einer journald-Konfigurationsdatei begrenzen. Das erfordert Admin-Zugriff.

## Payload-Retention

Der Retention-Job loescht erfolgreich verarbeitete Payloads standardmaessig sieben Tage nach
`parsed_at`. Die dauerhafte Fachzeile mit derselben ID und die vollstaendige Fehlerhistorie in
`gdelt_processing_errors` bleiben erhalten. Payloads ohne passende Fachzeile werden unabhaengig
von ihrem Alter nicht geloescht.

```properties
gdelt.retention.enabled=true
gdelt.retention.initial-delay=PT2M
gdelt.retention.poll-interval=PT1H
gdelt.retention.period=PT168H
gdelt.retention.batch-size=1000
gdelt.retention.max-batches-per-run=10
```

Ein Batch verarbeitet je Datensatztyp hoechstens `gdelt.retention.batch-size` Zeilen in der
deterministischen Reihenfolge `parsed_at, id`. Jeder Datensatztyp wird in einer eigenen, begrenzten
Transaktion geloescht. Pro Scheduler-Lauf werden maximal
`gdelt.retention.max-batches-per-run` solcher Batches ausgefuehrt. Das Abschluss-Log weist die
geloeschten EVENTS-, MENTIONS- und GKG-Payloads getrennt aus.

Loeschbare und aufgrund der Frist oder fehlender Fachzeile zurueckgehaltene Payloads fuer die
Standardfrist von sieben Tagen:

```powershell
docker compose exec postgres psql -U gne -d gne -c "with retention as (select current_timestamp - interval '7 days' as cutoff), payloads as (select 'EVENTS' as dataset_type, domain_row.parsed_at from gdelt_event_payloads payload left join gdelt_events domain_row on domain_row.id = payload.id union all select 'MENTIONS', domain_row.parsed_at from gdelt_mention_payloads payload left join gdelt_mentions domain_row on domain_row.id = payload.id union all select 'GKG', domain_row.parsed_at from gdelt_gkg_payloads payload left join gdelt_gkg domain_row on domain_row.id = payload.id) select dataset_type, count(*) filter (where parsed_at <= cutoff) as eligible_payload_rows, count(*) filter (where parsed_at is null or parsed_at > cutoff) as retained_payload_rows from payloads cross join retention group by dataset_type order by dataset_type;"
```

Nach dem Cleanup ist `raw_tsv` nicht mehr in der Datenbank vorhanden. Eine Wiederherstellung ist
nur aus einem externen Datenbank-Backup oder durch erneuten Import der unveraenderten Quelldatei
moeglich; Object-Storage-Archivierung ist nicht Bestandteil des Jobs. Vor einer Verkuerzung der
Frist muessen deshalb Backup- und Reimport-Anforderungen betrieblich geprueft werden.

## Tests

```powershell
docker compose up -d
cd engine
.\mvnw.cmd verify
```

Die PostgreSQL-Integrationstests nutzen die lokale Compose-Datenbank unter `localhost:5432`, legen
temporaere Schemas an und entfernen sie nach dem Test wieder. Der gemeinsame Pipeline-Test deckt
Download, Payload-Import, Parsing, Normalisierung und Article-Extraktion fuer EVENTS, MENTIONS und
GKG ab.

## Story-Titel-Inputs und Embeddings

Die periodischen Jobs erzeugen nur fuer die konfigurierte `ACTIVE`-Clustering-Version aktuelle
`story_article_inputs`. Eine `SHADOW`-Version wird ausschliesslich durch einen explizit gestarteten
Release-Evaluationslauf verarbeitet. Verwendbare, normalisierte Titel werden mit dem in der jeweiligen Version
gespeicherten Modell eingebettet. Identische fachliche Artefaktschluessel verwenden genau eine
Zeile in `story_embedding_artifacts`; jeder Provider-Versuch steht dauerhaft in
`story_embedding_attempts`.

```properties
stories.embeddings.api-key=${OPENAI_API_KEY:}
stories.embeddings.base-url=https://api.openai.com/v1
stories.embeddings.timeout=PT30S
stories.embeddings.batch-size=100
stories.embeddings.max-batches-per-run=10
stories.embeddings.incremental.enabled=true
stories.embeddings.incremental.initial-delay=PT45S
stories.embeddings.incremental.poll-interval=PT5M
stories.embeddings.repair.enabled=true
stories.embeddings.repair.batch-size=500
stories.embeddings.repair.cron=0 15 3 * * *
stories.embeddings.repair.zone=UTC
```

Der API-Schluessel wird ausschliesslich aus `OPENAI_API_KEY` beziehungsweise einer externen
Spring-Konfigurationsquelle gelesen und nie protokolliert. Ohne Schluessel bleiben verwendbare
Artefakte `PENDING`; `StoryEmbeddingHealth.report()` meldet `MODEL_CALLS_DISABLED`. Temporaere
Fehler verwenden 1 Minute, 5 Minuten, 15 Minuten, 1 Stunde und 6 Stunden Backoff, wobei
`Retry-After` bei Rate Limits Vorrang hat. Nach fuenf retryfaehigen Fehlern bleibt das Artefakt mit
leerem `next_retry_at` sichtbar und wird nicht automatisch erneut aufgerufen.

Operative Zustaende und Rueckstand:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select status, count(*) from story_embedding_artifacts group by status order by status;"
docker compose exec postgres psql -U gne -d gne -c "select status, attempt_count, count(*) from story_embedding_artifacts where status <> 'READY' group by status, attempt_count order by status, attempt_count;"
docker compose exec postgres psql -U gne -d gne -c "select status, error_code, count(*) from story_embedding_attempts group by status, error_code order by status, error_code;"
```

Micrometer stellt die Zaehler `stories.embedding.model.calls`, `stories.embedding.attempts`,
`stories.embedding.failures`, `stories.embedding.inputs.processed` und den Timer
`stories.embedding.provider.latency` bereit. `stories.embedding.artifacts` weist die Zustaende
per `status`-Tag aus; `stories.embedding.backlog` misst den offenen Rueckstand.

## Story-Snapshots und Kandidatenpaare

Der inkrementelle Snapshot-Job verarbeitet ausschliesslich die `ACTIVE`-Version. Explizite
Release-Evaluationslaeufe koennen eine `SHADOW`-Version auf demselben Watermark verarbeiten. Pro Version friert er die aktuellen Inputs bis zum Lauf-Watermark
atomar in `story_snapshots` und `story_snapshot_members` ein, auch unbrauchbare Titel und
Inputs ohne fertiges Embedding. Nur eingefrorene `READY`-Vektoren gehen in die Paarberechnung ein. Anschliessend
validiert er die kanonischen Float32-Vektoren und berechnet innerhalb des versionierten
24-, 48- oder 72-Stunden-Fensters alle Cosine-Similarities ohne Top-k-Begrenzung.

```properties
stories.snapshots.max-versions-per-run=4
stories.snapshots.claim-timeout=PT30M
stories.snapshots.incremental.enabled=true
stories.snapshots.incremental.initial-delay=PT1M
stories.snapshots.incremental.poll-interval=PT5M
stories.snapshots.backfill.enabled=false
stories.snapshots.backfill.max-versions-per-run=3
stories.snapshots.backfill.initial-delay=PT2M
stories.snapshots.backfill.poll-interval=PT1H
# erforderlich, wenn Backfill aktiviert wird:
stories.snapshots.backfill.watermark=2026-07-25T00:00:00Z
```

Der Backfill ist standardmaessig ausgeschaltet. Sein festes Watermark begrenzt die Eingabemenge
auf `effective_at <= watermark` und macht wiederholte Aufrufe idempotent. Fuer einen manuellen
Reprocessing-Aufruf steht `StorySnapshotService.reprocess(watermark, maxVersions)` bereit.

Ein reproduzierbarer Lauf gegen einen eingefrorenen produktionsnahen Snapshot kann als
One-shot-Benchmark gestartet werden. Alle regulaeren Jobs bleiben dabei deaktiviert:

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.arguments=--spring.main.web-application-type=none --gdelt.ingestion.enabled=false --gdelt.staging.enabled=false --gdelt.retention.enabled=false --articles.enabled=false --stories.embeddings.incremental.enabled=false --stories.embeddings.repair.enabled=false --stories.snapshots.incremental.enabled=false --stories.snapshots.backfill.enabled=false --stories.snapshots.benchmark.watermark=2026-10-24T16:57:16.034881Z'
```
`max-versions-per-run` begrenzt jeweils die Anzahl der Versionen. Ein `RUNNING`-Claim darf nach
`claim-timeout` mit demselben Snapshot, derselben Run-Zeile und einem neuen Fencing-Token
wiederaufgenommen werden. Snapshot-Erzeugung und Run-Claim liegen unter demselben
transaktionalen Versions-Lock. Solange ein frischer `RUNNING`-Run fuer eine Version existiert,
erzeugt auch ein neu gestarteter oder konkurrierender Worker fuer diese Version keinen weiteren
Snapshot.

Inkrementelle Laeufe speichern hoechstens zwei Paarentscheidungen pro geaendertem Artikel.
Der Job speichert den staerksten positiven Treffer und bei Abweichung das Paar fuer die
gewaehlte Zuordnung. Ohne positiven Treffer speichert er den besten Vergleich unterhalb
der Schwelle als `UNCERTAIN`. Backfill und Reprocessing speichern weiterhin alle positiven
Treffer und die beste Diagnose je Artikel ohne positiven Treffer. Die Publikation
schreibt Stories, Mitgliedschaften, Assignment-Entscheidungen, Paarentscheidungen und
den Publish-Nachweis in einer Transaktion.
Die exakte Suche nutzt die Sortierung nach `effective_at, article_ref`, um Vergleiche auf
das konfigurierte Zeitfenster zu beschraenken.

Operative Kontrollen:

```powershell
docker compose logs --since 30m engine
docker compose exec postgres psql -U gne -d gne -c "select version.version_key, run.run_mode, run.status, run.read_article_count, run.candidate_count, run.failed_article_count, run.started_at, run.completed_at from story_processing_runs run join story_clustering_versions version on version.id = run.clustering_version_id order by run.started_at desc limit 20;"
docker compose exec postgres psql -U gne -d gne -c "select version.version_key, max(run.completed_at) as last_success from story_clustering_versions version left join story_processing_runs run on run.clustering_version_id = version.id and run.run_mode = 'INCREMENTAL' and run.status = 'SUCCEEDED' where version.status = 'ACTIVE' group by version.version_key;"
docker compose exec postgres psql -U gne -d gne -c "select relation, pg_total_relation_size(relation) as bytes from (values ('story_pair_decisions'::regclass), ('story_snapshot_members'::regclass)) as tables(relation);"
docker compose exec postgres psql -U gne -d gne -c "select version.version_key, count(distinct snapshot.id) as snapshots, count(member.*) as members from story_snapshots snapshot join story_clustering_versions version on version.id = snapshot.clustering_version_id left join story_snapshot_members member on member.snapshot_id = snapshot.id group by version.version_key order by version.version_key;"
docker compose exec postgres psql -U gne -d gne -c "select result, top_one_below_threshold, count(*) from story_pair_decisions group by result, top_one_below_threshold order by result, top_one_below_threshold;"
```

`last_success` basiert auf dem gespeicherten Laufstatus und bleibt nach einem Neustart
verfuegbar. Die Tabellengroessen enthalten Indizes. Das Abschluss-Log des inkrementellen
Jobs zeigt den belegten Heap vor und nach dem Lauf sowie das JVM-Limit in Bytes. Fuer
Auslastung waehrend des Laufs JVM-GC-Logging mit `JAVA_TOOL_OPTIONS=-Xlog:gc` in der
Umgebung des Engine-Prozesses aktivieren und das Engine-Log verfolgen.

Micrometer stellt `stories.snapshot.created`, `stories.snapshot.reused`,
`stories.snapshot.members`, `stories.snapshot.candidates`, `stories.snapshot.failures`, den
resultatgetaggten Zaehler `stories.snapshot.pairs` und den Timer
`stories.snapshot.processing.latency` bereit.

Der Publisher prueft den Claim-Timeout als Lease, den neuesten Fencing-Token und den
optimistischen Story-Stand. Bei Konflikt oder Ablauf rollt die gesamte Publish-Transaktion
zurueck; der Run wird als fehlgeschlagen markiert und ist retryfaehig. Ein bereits publizierter
Snapshot bleibt ein No-op. Noch nicht publizierte Snapshots hinter einem neueren Commit
(geordnet nach Watermark, dann Snapshot-ID) werden `DISCARDED`.

Split-Nominierung und anschliessende Merge-Auswahl erhalten bestehende IDs deterministisch.
Unveraenderte Mitgliedschaften erzeugen keine neuen Mitgliedschaftszeilen. Stories schliessen
nach 72 Stunden ohne Aenderung beziehungsweise neues Input-Ereignis und oeffnen bei Aenderungen
wieder. Titel ohne Inhalt erhalten `TITLE_MISSING` oder `TITLE_GENERIC`; ein im Snapshot
fehlender fertiger Vektor ergibt `EMBEDDING_NOT_READY`, auch wenn er beim Retry inzwischen
vorliegt. Bisherige Mitglieder mit einer Zeitkorrektur hinter dem Watermark werden ebenfalls
eingefroren und mit `AFTER_WATERMARK` abgemeldet. Shadow-Ergebnisse werden erst nach
expliziter Promotion produktsichtbar; danach aktualisieren weitere Laeufe die aktive Version.

Zusaetzlich melden `stories.publish.runs` (`result`), `stories.publish.conflicts` und
`stories.publish.results` (`kind`) Publikationen, Wiederholungen, verworfene Laeufe,
Konflikte sowie neue, erweiterte, geschlossene, wiedereroeffnete, gemergte, gesplittete und
abgeloeste Stories, Singletons, Mitgliedschaften und `UNASSIGNED` nach Grund. Ergebniszaehler
werden erst nach erfolgreichem Commit erhoeht und summieren die Ergebnisse je Lauf.

Nach einem JVM-Heap-Abbruch die Anwendung mit dem korrigierten Build neu starten.
Ein dabei hinterlassener `RUNNING`-Claim wird nach seinem regulaeren 30-Minuten-Timeout
automatisch erneut aufgenommen; der Timeout beginnt bei `started_at`, nicht beim Neustart.
Der Partitionscache ist auf 65.536 Scores begrenzt. Die Publikation clustert unabhaengige
Gruppen des exakten Kandidatengraphen separat und behaelt keine Merge-Diagnosehistorie im Heap.
Die Paarberechnung bleibt exakt; grosse zusammenhaengende Gruppen und dichte Paarmengen
muessen weiterhin hinsichtlich Laufzeit und Speicher vermessen werden.

### Aufbewahrung der Story-Snapshot-Daten

Die Aufbewahrung ist nach der [isolierten 107k-Pruefung](performance/story-snapshot-retention-2026-11-26.md)
standardmaessig eingeschaltet. Die [223k-Nachpruefung](performance/gem129-statistics-retention-2026-11-29.md)
begruendet kleinere Batches unter denselben Zeitgrenzen.
Die [Nachpruefung vom 1. Dezember](performance/gem129-checkpointed-retention-2026-12-01.md)
dokumentiert fortsetzbare Vorbereitung, kompakte Statistikmengen und deren
Pruefung bei inzwischen groesseren Snapshots.
`STORIES_SNAPSHOTS_RETENTION_ENABLED=false` schaltet
sie explizit aus. Der Job verdichtet aeltere, erfolgreich publizierte inkrementelle
Snapshots sowie einzelne fehlgeschlagene oder verworfene inkrementelle Laeufe ohne
Publikation, sobald ein erfolgreicher publizierter Snapshot derselben Version einen
hoeheren Wasserstand hat. Die drei neuesten Publikationen pro
Version und Laeufe mit Abschluss in den letzten 30 Minuten bleiben vollstaendig erhalten.
Dasselbe gilt fuer die Freigabebasis, Backfill, Reprocessing und wiederholbare Laeufe.
Story-Zuordnungen und aktuelle Mitgliedschaften bleiben verfuegbar.
Begonnene Archive werden zuerst abgeschlossen; danach haben erfolgreiche
Publikationen Vorrang vor ueberholten Fehlversuchen. Bereits teilweise archivierte
Snapshots werden nicht erneut als Retry verwendet. Laufprotokolle, globale
Artikel-Inputs und Embedding-Artefakte bleiben erhalten.

Ein verdichteter Snapshot behaelt maximal ein Diagnosepaar pro Assignment-Entscheidung
und die von diesen Entscheidungen und Paaren referenzierten Snapshot-Mitglieder.
Fuer die Artikelstatistik bleiben die Abstaende zwischen aufsteigend sortierten IDs
erhalten. Vor Kompression fallen acht Byte pro Artikel zuzueglich Array-Overhead an,
rund 0,4 MiB bei 50.000 Artikeln. Ein synthetischer PostgreSQL-17-Test mit 50.175 IDs
benoetigte nach Kompression je Snapshot 4,6 bis 6,3 KiB. Die Archivdaten wachsen mit der
Zahl der verdichteten Snapshots.
Beim regulaeren Fuenf-Minuten-Takt umfasst das 30-Minuten-Fenster rund sechs volle
Snapshots je Version. Freigabe-, Backfill- und Reprocessing-Snapshots, laufende Jobs und
ein eventueller Bereinigungsrueckstand kommen hinzu.

Der Job startet nach zwei Minuten und wartet eine Minute zwischen Durchlaeufen.
Aufbewahrung und Artikelmengen-Nachbereitung teilen einen eigenen Scheduler
`snapshotMaintenanceScheduler` mit genau einem Thread. Boots Standardscheduler
bedient weiterhin die regulaeren Import-, Embedding- und Story-Jobs seriell.
Die Wartung kann dadurch bei freier Versionssperre auch waehrend eines langen
Vordergrundjobs fortschreiten. Waehrend Freeze oder Publikation wartet sie ueber
den unveraenderten nichtblockierenden Lockversuch auf einen spaeteren Poll.
CPU-/RAM-Grenzen und die folgenden Arbeitsbudgets gelten weiterhin; parallele
Datenbank-I/O ist bei der Live-Abnahme mit zu beobachten.
Standardmaessig verarbeitet er hoechstens 32 Transaktionen je Durchlauf und entfernt
pro Transaktion bis zu 5.000 Zeilen je Tabelle, maximal 160.000 je Tabelle und Poll.
Das hoehere Pollbudget schafft mehr Aufholreserve fuer vorhandene Althistorie
und wachsende Vollkopien. Das Log meldet Snapshot-ID und die
entfernten Zeilen sowie `archiveMs` und `elapsedMs`. Die Archivvorbereitung
unterliegt denselben Zeitgrenzen und speichert ihren Fortschritt zwischen Batches.
Sie schreibt keine teilweise sichtbare Artikelstatistik.
Die Mitgliedsloeschung adressiert die ausgewaehlten Tupel im selben Statement,
statt fuer jeden Batch den gesamten verbleibenden Snapshot erneut einzulesen.
Je SQL-Statement werden hoechstens 1.000 Mitglieder geloescht, damit die
zeilenweisen Fremdschluesselpruefungen das Statementbudget einhalten koennen.
Die Teilabfragen teilen sich dieselbe Transaktion mit weiterhin hoechstens
5.000 Mitgliedern und fuenf Sekunden Budget; ein Fehler rollt alle Teile zurueck.
Migration V40 ergaenzt unter PostgreSQL einen abdeckenden Index auf
`story_article_inputs (id) INCLUDE (article_id)` fuer Archivierung und Statistik.
Der Index wird beim Anwendungsstart transaktional aufgebaut; er aendert keine
Artikeldaten und erhoeht keine Zeit- oder Speichergrenzen.
V41 setzt fuer `story_snapshot_members` den `autovacuum_vacuum_scale_factor`
auf `0.01`, damit geloeschte Versionen frueher normale Wartung ausloesen.
V42 setzt fuer `story_article_inputs` den
`autovacuum_vacuum_insert_scale_factor` auf `0.01`. Das unterstuetzt die zeitnahe
Pflege der Sichtbarkeitskarte fuer heapfreie Zugriffe ueber V40.
V43 setzt ausschliesslich fuer `story_snapshot_members` das native
`autovacuum_vacuum_cost_limit` auf `50` und den `autovacuum_vacuum_cost_delay`
auf `10` Millisekunden. Diese Kostensteuerung drosselt die automatische Wartung;
sie ist kein harter I/O-Deckel und kann deren Laufzeit verlaengern. Ihre Wirkung
auf I/O-Konkurrenz, API-Laufzeiten und Bereinigungsrueckstand muss beobachtet werden.
Alle Overrides gelten nur fuer die jeweilige Tabelle. Globale Einstellungen,
Basisschwellen und Analyze-Parameter bleiben unveraendert, ebenso die
Retentionsbatches von 5.000 Zeilen mit maximal 32 Batches und deren Zeitgrenzen.
Der Job muss trotzdem mehr Mitglieder verdichten als neu hinzukommen;
die Wartungseinstellung ersetzt keinen Durchsatznachweis.

```properties
stories.snapshots.retention.statement-timeout=PT2S
stories.snapshots.retention.lock-timeout=PT0.25S
stories.snapshots.retention.transaction-timeout=PT5S
```

Diese Grenzen gelten lokal fuer die jeweilige Transaktion. Der Job versucht den
Versions-Lock ohne Wartezeit zu erwerben. Ein SQL- oder Lock-Timeout rollt den
gesamten aktuellen Batch einschliesslich einer neu angelegten Archivzeile zurueck.
Der naechste Poll setzt am letzten erfolgreich committeten Batch fort; ein
Prozessneustart braucht keinen zusaetzlichen Fortschrittsstand. Bei Zeitueberschreitung
meldet der Job `yielded`, gibt die Versionssperre frei und bearbeitet diese Version
erst im naechsten Poll weiter. 32 Batchversuche mit je fuenf Sekunden begrenzen
die Bereinigungsarbeit eines Polls auf maximal 160 Sekunden bei den Standardwerten.
Auch abgebrochene Versuche zaehlen, andere
Versionen teilen dieses Batchbudget. Leere Versionen werden nur kurz geprueft.
Wiederholte Timeouts sind kein erfolgreicher Abbau: Rueckstand und Archivkosten
pruefen, bei langsamen Loeschungen die Batchgroesse senken. Die Archivvorbereitung
muss im gemessenen Zeitbudget abschliessen, bevor eine Aktivierung freigegeben wird.

PostgreSQL kann freigegebene Seiten nach dem regulaeren Vacuum
wiederverwenden. Fuer die Messung des Speicherbudgets die physischen Tabellengroessen
ueber mehrere Laeufe beobachten. Die Aufbewahrungsmigrationen ergaenzen Indizes.
Fuer den Migrationsstart entsprechend Platz fuer Indizes und WAL vorhalten.

V44 speichert exakte, komprimierte Artikelmengen je Snapshot. Neue Snapshots bauen
sie vor Abschluss ihrer Freeze-Transaktion auf. Vorhandene erfolgreiche Snapshots
werden standardmaessig nach zehn Sekunden in einem Hintergrundlauf nachbereitet:

```properties
stories.snapshots.article-sets.backfill.enabled=true
stories.snapshots.article-sets.backfill.initial-delay=PT10S
stories.snapshots.article-sets.backfill.poll-interval=PT1S
```

Dieser Lauf bevorzugt die aktive Version und dort noch nicht archivierte, neuere
Snapshots. Er beginnt hoechstens 16 Seiten mit je 5.000 Eingaben und startet nach
einer Sekunde keine weitere Seite im selben Poll. Jede Seite erhaelt eine eigene
Transaktion mit zwei Sekunden Transaktions-, einer Sekunde Statement- und
50 Millisekunden Lockbudget.
Er versucht denselben Versions-Lock ohne Wartezeit. Unvollstaendige Mengen sind
fuer die Statistik unsichtbar; bis zum Abschluss bleibt deren exakter bisheriger
Lesepfad aktiv. Fertige Mengen sind durch einen PostgreSQL-Trigger unveraenderlich.

V45 ergaenzt getrennte Vorbereitungsdaten fuer die Retention. Je Batch wird eine
Artikelmengen-Seite, die Archiv-ID-Abstandsliste oder eine Seite mit hoechstens
256 Assignment-Entscheidungen vorbereitet. Auch leere Evidenzseiten verschieben
den gespeicherten Cursor. Bei einem neuen Run-Fencing-Token wird nur die
Paarvorbereitung neu begonnen. Der sichtbare Archivmarker entsteht erst nach
vollstaendiger Vorbereitung zusammen mit den ersten Loeschungen. Scheitert diese
Transaktion, bleiben vorher committete Vorbereitungsschritte erhalten. Nach
Abschluss werden die temporaeren Vorbereitungsdaten entfernt; die kompakte
Artikelmenge bleibt fuer die Statistik erhalten. Schutzregeln und Zeitgrenzen
werden dadurch nicht gelockert. Snapshot-Mitglieder bleiben weiterhin Vollkopien;
der Fix beseitigt deren blockierte Bereinigung, nicht deren Erzeugung.

Vor dem ersten Betrieb mit vorhandenen Altdaten eine verifizierte Sicherung und
ausreichenden Platz fuer WAL und Archiv vorhalten. Beim Rollout vorhandene explizite
`STORIES_SNAPSHOTS_RETENTION_ENABLED=false`-Overrides pruefen: Sie bleiben wirksam.
Die alten Snapshots werden ueber dieselben begrenzten Batches abgebaut; keine
Einmalbereinigung, kein Reset und kein `VACUUM FULL` sind erforderlich.

Rueckweg: `STORIES_SNAPSHOTS_RETENTION_ENABLED=false` setzen und die Engine neu starten.
Bereits committete Verdichtungen bleiben fachlich gueltig; angefangene Batches werden
beim Abbruch vollstaendig zurueckgerollt. Das Abschalten stellt geloeschte redundante
Mitglieder/Paarentscheidungen nicht wieder her. Falls deren physische Vollkopien
benoetigt werden, die Sicherung in einer getrennten Datenbank wiederherstellen und
pruefen, bevor ein Datenbankwechsel erfolgt. Artikelhistorie, aktuelle Mitgliedschaften,
Assignments, Diagnosebelege und exakte Statistik bleiben auch ohne Restore erhalten.

Nach Aktivierung `yielded`, Archive, Loeschmengen und Tabellen-/Indexgroessen ueber
mehrere regulaere Zyklen beobachten. Der 107k-Test brauchte elf Batches pro
bereinigtem Snapshot, also zwei Standardpolls. Die 40 Batches im Test sind eine
simulierte Obergrenze. Beim echten `fixedDelay` kommt die Poll-Laufzeit zur
einminuetigen Wartezeit hinzu; weitere Scheduler-Arbeit kann den Takt verzoegern.
Das Altersfenster, geschuetzte Snapshots und andere Versionen kommen zum Bestand
hinzu. Vacuum ersetzt keine Kontrolle des Indexwachstums: Erhaltene Diagnosemitglieder
koennen duenn belegte Indexseiten zuruecklassen. Der Messbericht weist dieses
Restwachstum aus; sofort kleinere Dateien oder ein physisches Indexplateau werden
nicht zugesagt. Eine spaetere Indexwartung ist gesondert zu planen.

### Inkrementelle Berechnung unter Last pruefen

Mit einer isolierten, produktionsnahen Kopie und dem JVM-Heap-Limit des VPS pruefen.
Der erste Lauf enthaelt den Rueckstau. Als Lastreferenz dienen 50.175 Artikel und rund
48,3 Millionen Kandidatenvergleiche aus dem Vorfall vom 24. November 2026. Fuer mindestens
zwei weitere Laeufe jeweils neue verarbeitbare Inputs zufuehren und die neuen
`INCREMENTAL`-Laeufe anhand ihrer Startzeit und des Status `SUCCEEDED` nachweisen.
Heap-Auslastung in den GC-Logs, Kandidatenanzahl und die beiden Tabellengroessen vor und nach
den Laeufen erfassen. Fuer die Speicherpruefung die Snapshot-Aufbewahrung in der isolierten
Umgebung einschalten und bis zum Abschluss der Verdichtung messen.

Waehrenddessen Artikel- und Story-API ueber den Proxy in einer getrennten Shell abfragen.
`api_base` ist beim lokalen Compose-Stack `http://localhost:5173/api`, auf dem VPS
`https://sentinel-gem.com/api`.

```bash
api_base=${api_base:-http://localhost:5173/api}
while true; do
  for path in 'articles?limit=1' 'stories?limit=1'; do
    curl --fail --silent --show-error --max-time 5 --output /dev/null \
      --write-out '%{http_code} %{time_total}s %{url_effective}\n' "$api_base/$path" || exit 1
  done
  sleep 5
done
```

Fuer die Wiederaufnahme nach den Last- und Speicherpruefungen in der bestehenden
Host-Datei `$HOME/sentinel-gem-vps/.env` die Schalter
`STORIES_SNAPSHOTS_INCREMENTAL_ENABLED=true` und
`STORIES_SNAPSHOTS_RETENTION_ENABLED=true` setzen. `STORIES_VISIBLE_VERSION` auf den
Schluessel der freigegebenen `ACTIVE`-Version setzen. Das regulaere `deploy` liest
diese Datei bei jedem Compose-Start. Auf dem VPS die Compose-Befehle mit
`-f compose.yaml -f compose.vps.yaml` ausfuehren und nach dem Deployment einen
neu publizierten Story-Eintrag aus dieser Version pruefen.
Bei einer verorteten Story muss dieselbe ID auch in `/api/stories/map-positions` und
im entsprechenden Kartenzeitraum sichtbar sein.

### Begrenzte inkrementelle Rueckstaulaeufe

`stories.snapshots.incremental.max-changed-articles` begrenzt einen regulaeren
inkrementellen Lauf in der ausgelieferten Konfiguration auf 500 neue oder geaenderte, fertig
eingebettete Artikel. Neueste Artikel haben Vorrang, damit ein Rueckstau die
aktuelle Karte nicht bis zum vollstaendigen Aufholen leer haelt. Der restliche
Rueckstau bleibt fuer spaetere Laeufe offen. Bei dauerhaft hoeherem Eingang als
Verarbeitungsdurchsatz koennen aeltere Aenderungen entsprechend warten.
Der bisherige VPS-Override ist damit auch im Repository hinterlegt und bleibt
bei einem Deployment ohne zusaetzliche JVM-Property erhalten.

Noch nicht ausgewaehlte Aenderungen bestehender Mitglieder behalten ihren zuletzt
veroeffentlichten Titel, Fingerprint und Embedding-Artefakt aus dem geschuetzten
Assignment-Snapshot. Kandidatenzeitfenster und betroffene Gruppen werden weiterhin
vollstaendig verglichen; Backfill und Reprocessing bleiben unveraendert.

Das Artikellimit ist kein absolutes Vektor- oder Heap-Limit: zeitlich verstreute
historische Korrekturen und grosse betroffene Gruppen koennen weiterhin viele
Kandidaten benoetigen. Fuer eine Wiederaufnahme zunaechst kleine Batches, Heap,
Laufdauer, API-Antwortzeiten und Snapshot-Aufbewahrung beobachten. Jeder Batch
schreibt weiterhin einen vollstaendigen logischen Snapshot. Ein schnellerer
Scheduler-Takt allein behebt deshalb keinen Durchsatzengpass.

Nach einem JVM-Absturz kann ein Lauf bis zum Ablauf von
`stories.snapshots.claim-timeout` als `RUNNING` gelten. Schnelle `reused`-Laeufe
waehrend dieser Frist sind kein Nachweis neuer Veroeffentlichungen. Fuer den
Betriebsnachweis erfolgreiche neue Laeufe und aktuelle verortete Stories pruefen.

Ein weiterer Engpass kann die Veroeffentlichung abgelaufener, unveraenderter
Stories sein. Die Menge der Stories mit neuer Mitgliederevidenz wird deshalb
unkorreliert abgefragt und per `NOT IN` ausgeschlossen. `story_memberships.story_id`
ist nicht NULL. Ein korreliertes `NOT EXISTS` konnte bei unterschaetzten Zeilenzahlen
einen quadratischen Nested-Loop-Anti-Join erzeugen. Bei einer Diagnose zuerst
`EXPLAIN` ohne `ANALYZE` verwenden, statt die teure Abfrage zusaetzlich auszufuehren.

## Importstatus

Letzte erfolgreich importierte Dateien:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select dataset_type, source_timestamp, row_count, completed_at, source_file from gdelt_import_files where status = 'COMPLETED' order by completed_at desc limit 10;"
```

Letzte vollstaendig importierte Zeitfenster:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select source_timestamp, count(*) as completed_files, sum(row_count) as rows from gdelt_import_files where status = 'COMPLETED' group by source_timestamp having count(*) = 3 order by source_timestamp desc limit 10;"
```

Fehlgeschlagene Dateien:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select dataset_type, source_timestamp, status, error_message, completed_at, source_file from gdelt_import_files where status = 'FAILED' order by completed_at desc limit 20;"
```

Import-Zusammenfassung:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select status, dataset_type, count(*) as files, sum(row_count) as rows from gdelt_import_files group by status, dataset_type order by status, dataset_type;"
```

## Pipeline-Health

EVENTS, MENTIONS und GKG verwenden ein gemeinsames Persistenzmodell: Die temporaeren Payloads
liegen in `gdelt_event_payloads`, `gdelt_mention_payloads` und `gdelt_gkg_payloads`; erfolgreich
geparste und normalisierte Fachzeilen liegen mit derselben ID in `gdelt_events`, `gdelt_mentions`
und `gdelt_gkg`. `gdelt_pipeline_health_view` weist Payloads, Payloads ohne Fachzeile, offene
Processing-Fehler und vorhandene Fachzeilen je Datensatztyp getrennt aus:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select dataset_type, payload_rows, pending_payload_rows, open_processing_errors, domain_rows from gdelt_pipeline_health_view order by dataset_type;"
```

## Processing-Fehler

Jeder fehlgeschlagene Parsing-Versuch wird dauerhaft in `gdelt_processing_errors` protokolliert.
Die unveraenderte Quellzeile liegt bis zu einer erfolgreichen Verarbeitung und dem anschliessenden
Ablauf der Retention ausschliesslich in der jeweiligen Payload-Tabelle; sie wird nicht in der
Fehlerhistorie dupliziert. Der Parser versucht Payloads ohne Fachzeile bei spaeteren Laeufen erneut.
Zwischen zwei Versuchen derselben fehlerhaften Quellzeile liegt mindestens
`gdelt.staging.retry-delay` (Standard: `PT1M`), damit ein Scheduler-Lauf keine unmittelbare
Retry-Schleife erzeugt. Bei Erfolg erhalten alle offenen Fehler derselben Kombination aus
`dataset_type` und `source_row_id` einen Wert in `resolved_at`.

Offene Fehler:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select dataset_type, failed_step, error_code, count(*) as attempts from gdelt_processing_errors where resolved_at is null group by dataset_type, failed_step, error_code order by dataset_type, failed_step, error_code;"
```

Fehlerhistorie einer Quellzeile:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select id, dataset_type, source_row_id, failed_step, error_code, occurred_at, resolved_at from gdelt_processing_errors where dataset_type = 'EVENTS' and source_row_id = 4711 order by occurred_at, id;"
```

Historische und weiterhin offene Versuche:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select dataset_type, resolved_at is null as open, count(*) as attempts from gdelt_processing_errors group by dataset_type, resolved_at is null order by dataset_type, open desc;"
```

Payloads ohne Fachzeile fuer alle Datensatztypen:

```powershell
docker compose exec postgres psql -U gne -d gne -c "select * from gdelt_pipeline_health_view where pending_payload_rows > 0 order by dataset_type;"
```


## Story-Version automatisiert pruefen und freigeben (ART-039, ART-049)

Der lokale Release-Befehl prueft zuerst Status, Wasserstaende, laufende Verarbeitung sowie
fehlende oder veraltete Inputs. Danach verarbeitet er ausschliesslich die Kandidatenversion in
begrenzten Embedding-Batches, publiziert einen idempotenten Snapshot auf dem Wasserstand der
aktiven Version und erzeugt die Review-Evidenz. Bereits fertige Inputs, Embeddings, Snapshots und
Runs werden wiederverwendet. `OPENAI_API_KEY` muss gesetzt sein, falls noch Embeddings fehlen.

Review ohne Statuswechsel:

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.arguments=--spring.main.web-application-type=none --gdelt.ingestion.enabled=false --gdelt.staging.enabled=false --gdelt.retention.enabled=false --articles.enabled=false --stories.embeddings.incremental.enabled=false --stories.embeddings.repair.enabled=false --stories.snapshots.incremental.enabled=false --stories.snapshots.backfill.enabled=false --stories.release.candidate-version=story-mvp-title-embedding-24h-v1.1.0 --stories.release.holdout=../docs/analysis/ART-048-holdout-v1.json --stories.release.reviewed-by=Linus --stories.release.review-document=../docs/analysis/ART-048-holdout-review.md --stories.release.review-reason=Unveraenderter-Kandidat-fachlich-geprueft'
```

Die deaktivierten Hintergrundjobs halten den Datenstand waehrend des Release-Laufs stabil.
Metadatenwerte in `spring-boot.run.arguments` werden ohne Leerzeichen uebergeben.

Standardmaessig wird `../docs/analysis/ART-045-regression-cases-v1.json` getrennt vom unabhaengigen
Holdout ausgewertet. Das reproduzierbare Ergebnis landet in
`../docs/analysis/<candidate>-release-evidence.json`; beide Pfade koennen mit
`--stories.release.regression` und `--stories.release.evidence` ueberschrieben werden. Jede
Fortschrittsmeldung ist eine JSON-Logzeile mit `storyReleaseStep` und `elapsedMillis`. Ein Abbruch
nennt den Blocker; derselbe Befehl kann nach dessen Behebung erneut gestartet werden.

Die Evidenz bindet Holdout, Regressionen, Review, Zustimmung und Batch-Konfiguration ueber einen
Request-Hash an den Lauf. Vor der Statusaenderung wird atomar eine `PROMOTION_PENDING`-Evidenz
geschrieben. Falls der abschliessende Dateischreibvorgang scheitert, vervollstaendigt derselbe
Aufruf die Evidenz, ohne die Promotion zu wiederholen. Abweichende Eingaben werden nicht als
idempotente Wiederholung akzeptiert.

Eine Promotion erfordert zusaetzlich den ausdruecklichen Schalter und alle drei
Zustimmungsangaben:

```text
--stories.release.promote=true
--stories.release.approved-by=<fachlich Verantwortlicher>
--stories.release.approval-document=<Dokumentverweis>
--stories.release.approval-reason=<Begruendung>
```

Ohne diese Zustimmung bleibt der Kandidat `SHADOW`. Bei nicht bestandenen
`story-release-gates-v1` bleibt er ebenfalls unveraendert. Nach einer Promotion prueft der
Workflow genau eine `ACTIVE`-Version sowie eine erfolgreiche Story-Liste und Story-Detailabfrage.
Der Befehl stellt keine REST API bereit und beendet die Spring-Anwendung nach dem Lauf.

### Technischer Freigabevertrag

Der interne Spring-Service `StoryPromotionService` bietet `review(versionId, holdout)` und
`promote(review, holdout, approval)`. Es gibt dafuer keine REST API und keinen automatischen
Freigabejob. Ein administrativer Aufrufer verwendet denselben Service fuer Pruefung und Wechsel:

```java
var review = promotion.review(versionId, holdout);
// Diff und Evaluation fachlich pruefen und die Freigabe dokumentieren.
var approval = new StoryPromotionService.Approval(approvedBy, documentReference, reason);
var outcome = promotion.promote(review, holdout, approval);
```

Der Holdout enthaelt eine eigene Version, Herkunft, verantwortlichen Labelgeber, eine
Unabhaengigkeitserklaerung und begruendete Artikelpaare (`left`, `right`, `sameStory`, `rationale`).
Bei geaenderten Eingangsregeln enthaelt er zusaetzlich unabhaengige `inputQualityCases` mit
`articleRef`, `expectedDisposition`, optionalem `expectedExclusionReason` und `rationale`.
Die Artikelreferenzen sind vollstaendige URL-Hashes, pro Paar lexikalisch aufsteigend sortiert.
Nur eindeutige Labels verwenden; unsichere Paare vorher ausnehmen. Alle als `INCLUDE` erwarteten
Holdout-Artikel muessen im veroeffentlichten Kandidaten enthalten sein; `EXCLUDE`-Faelle duerfen
keine Story-Mitgliedschaft besitzen. Herkunft und Erklaerung muessen belegen, dass
weder diese Labels noch dieselben Ereignisse zur Schwellenwahl verwendet wurden. Dies ist
fachlich zu pruefen; das Programm kann eine falsche Unabhaengigkeitserklaerung nicht erkennen.

Die feste Gate-Version `story-release-gates-v1` verlangt mindestens 20 positive und 20 negative
Paare, Pairwise Precision >= 0,95 und Recall >= 0,90. Das sind konservative initiale
Freigabegrenzen, keine anhand eines neuen Holdouts optimierten Werte. Aenderungen erfordern
eine neue Gate-Version und einen weiteren unabhaengigen Holdout. URL- und Titel-Hashes aus
ART-032 werden durch `engine/src/main/resources/stories/art032-excluded-hashes.txt` ausgeschlossen;
ein Test gleicht dieses Manifest mit dem gesamten Korpus ab. Die Metriken werden aus den
veroeffentlichten Mitgliedschaften berechnet, nicht als fertige Erfolgswerte entgegengenommen.
Enthaelt der Holdout `inputQualityCases`, verwendet die Auswertung `story-release-gates-v2` und
verlangt zusaetzlich null Abweichungen bei Disposition, Ausschlussgrund und Story-Mitgliedschaft.

`review` prueft den erfolgreichen Publish-Run, aktuelle vollstaendige Inputs, Modellvertrag,
Embedding-Dimension und Vektorintegritaet sowie die Uebereinstimmung mit der rekonstruierten
Partition. Es liefert Storyanzahl, Singleton-Anteil, Mitgliedschaftsanzahl und geaenderte
Zuordnungen sowie Merge-/Split-Anzahl. `promote` wiederholt diese Pruefung und den ID-Abgleich.
Ein geaenderter Ausgangsstand oder Holdout verlangt ein neues Review samt Freigabe.

Promotionen werden serialisiert und sperren betroffene Versionen gegen normale Publisher.
Waehrend der Pruefung sind Input-Schreibzugriffe kurzzeitig gesperrt; bei grossen Datenmengen
kann die Rekonstruktion dauern. Public IDs, Identitaetsanker, urspruenglicher Entstehungszeitpunkt,
Versionsstatus und Audit werden gemeinsam committed. Alte Versionen werden `RETIRED`, die
neue Version `ACTIVE`; ein Unique-Index verhindert mehrere aktive Versionen. Erfolgreiche
Wiederholungen liefern `ALREADY_PROMOTED`, auch wenn die Version inzwischen wieder abgeloest ist.
Fehler rollen alle Aenderungen zurueck.

Das Audit in `story_clustering_version_status_history.reason` enthaelt JSON mit Review,
Gate-Version, Holdout samt Labels, Pruefergebnis und dokumentierter Freigabe. `changed_at`
protokolliert den Wechselzeitpunkt. `resolvePublicId` loest eine Public ID ausschliesslich
innerhalb der aktuellen aktiven Version auf. Oeffentliche Leser muessen Version und Story
in derselben SQL-Abfrage lesen. Interne Fremdschluessel verwenden weiterhin `stories.id`.

Die Promotion erfolgt nicht automatisch. Die erste fachliche Freigabe und Promotion der
24-Stunden-Version wurde mit ART-044 ausgefuehrt und ist in der
[Freigabeentscheidung](analysis/ART-044-release-decision.md) dokumentiert. Eine neue Version
benoetigt erneut einen unabhaengigen Holdout und eine dokumentierte fachliche Freigabe.
