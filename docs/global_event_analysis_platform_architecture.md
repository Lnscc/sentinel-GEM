# Sentinel-GEM - Projektuebersicht

Sentinel-GEM besteht aus einem Spring-Boot-Dienst, der GDELT-2.0-Daten importiert und daraus
abfragbare Artikel sowie versionierte, reproduzierbare Stories erzeugt, und einem React-Monitor
fuer das globale Lagebild.

```text
GDELT-Signale -> Artikel -> Stories -> Topics -> Themes
```

GDELT ist die Quelle, nicht das zentrale Produktmodell. Artikel buendeln Inhalte und Signale;
Stories sollen Berichte ueber dasselbe konkrete Geschehen gruppieren. Topics und Themes sind
spaetere Aggregationsstufen.

## Umfang

Implementiert sind:

- Import, Parsing und Normalisierung von GDELT EVENTS, MENTIONS und GKG;
- dauerhafte Fachzeilen, Fehlerhistorie, Pipeline-Health und Payload-Retention;
- deduplizierte Artikel mit GDELT-Signalen und lesender REST API;
- versionierte Titel-Inputs und OpenAI-Titel-Embeddings;
- unveraenderliche Snapshots, exakte Kandidatenpaar-Entscheidungen und deterministische
  Story-Partitionen;
- atomare Veroeffentlichung von Stories, aktuellen Mitgliedschaften und Begruendungen;
- kontrollierte Promotion einer Clustering-Version mit stabilen Public IDs;
- eine lesende Story REST API fuer eine konfigurierte Clustering-Version;
- ein globales Lagebild mit Live Map, geclusterten Story-Markern, Filtern, Story-Details und
  Links zu den zugehoerigen Quellen.

Noch nicht implementiert sind Topics und Themes.

Volltext-Crawling, Volltext-Embeddings, generative Zusammenfassungen und approximative
Vektorsuche gehoeren nicht zum aktuellen Story-MVP.

## Architektur

Die Anwendung ist ein modular gegliederter Monolith. Spring Scheduling startet die Jobs; JDBC
steuert die Persistenzpfade. PostgreSQL speichert die Laufzeitdaten, Flyway versioniert das
Schema.

```text
GDELT Masterfile
    -> Download und Payload-Import
    -> Parsing und Normalisierung
    -> GDELT-Fachzeilen
    -> URL-Normalisierung und Artikel-Upsert
    -> Artikel REST API
    -> Titel-Embedding
    -> Snapshot
    -> exakte Kandidatenpaare
    -> deterministische Story-Partition
    -> atomarer Publish
    -> konfigurierte sichtbare Version
    -> Story REST API
    -> React-Monitor mit Live Map und Story-Details
```

| Bereich | Verantwortung |
|---|---|
| `gdelt.discovery` | vollstaendige GDELT-Zeitfenster erkennen |
| `gdelt.raw` | Quelldateien laden und Payloads idempotent speichern |
| `gdelt.staging` | Payloads parsen, normalisieren und Fehler historisieren |
| `gdelt.retention` | erfolgreich verarbeitete Payloads fristgerecht entfernen |
| `articles` | URLs normalisieren, Artikel ableiten und REST-Abfragen bedienen |
| `stories.embedding` | Titel-Inputs, Embeddings, Retries und Health verwalten |
| `stories.snapshot` | Inputs einfrieren, Paare und Partition berechnen, Stories atomar publizieren und Versionen promovieren |
| `stories.query` | aktuelle Stories der konfigurierten Version ueber Public IDs lesen |
| `stories.api` | Story-Liste, Details, Laender und Kartendaten ueber HTTP bereitstellen |
| `monitor` | Stories filtern, geografisch darstellen und mit Artikeln und Quellen verknuepfen |

Das Lagebild (`/`) fragt alle 60 Sekunden bis zu 100 Stories fuer die letzten 6, 12 oder 24 Stunden ab.
Standard sind 24 Stunden. Die Liste zeigt zuerst Stories mit den meisten unterschiedlichen
Titel-Hashes, bei Gleichstand entscheidet `effective_to` absteigend, dann `public_id` aufsteigend.
Die API filtert Zeitraum, Land, Suchtext und optional den Kartenausschnitt vor der Seitenauswahl.
Die angezeigte Domainanzahl ist kein Mass fuer unabhaengige Berichte.
Die Karte laedt Positionen getrennt von der ersten Listenseite. MapLibre stellt nur Stories mit gueltigen Koordinaten
dar und clustert nahe Marker. Filter, Kartenausschnitt und ausgewaehlte Story werden in der URL
gespeichert. Das Lagebild hat keine eigenen Topic- oder Quellenfilter.
Explore (`/explore`) filtert Stories und Artikel auch nach exakter Quellendomain.
Die Statistik (`/statistics`) zeigt Betriebskennzahlen.

## Datenfluesse

Alle GDELT-Datensaetze folgen demselben Muster:

```text
*_payloads.id -> Parsing -> Fachtabelle.id -> article_id
```

Payloads enthalten die unveraenderte `raw_tsv`-Quellzeile. Erfolgreiche Fachzeilen verwenden
dieselbe ID und enthalten typisierte Werte. Der Retention-Job entfernt nur Payloads mit
vorhandener Fachzeile nach Ablauf der Frist. Fachzeilen, unverarbeitete Payloads und Fehler bleiben
erhalten.

Artikel werden ueber die normalisierte URL und ihren SHA-256-Hash dedupliziert. Titel und
Publikationszeitpunkt projiziert die API aus geeigneten GKG-Feldern.

Fuer die `ACTIVE`-Clustering-Version werden periodisch aktuelle Artikel-Inputs versioniert und
verwendbare Titel eingebettet; `SHADOW` wird nur in einer expliziten Evaluation verarbeitet. Der Snapshot-Job friert die Inputs ein und
berechnet innerhalb des versionierten Zeitfensters alle zulaessigen Paare mit exakter Cosine
Similarity. Treffer ab `0.700000` werden als `SAME_STORY`, die beste Diagnose ohne Treffer als
`UNCERTAIN` gespeichert. Aus den verwendbaren Snapshot-Mitgliedern entsteht anschliessend eine
deterministische Medoid-Partition. Unbrauchbare oder noch nicht fertige Inputs erhalten eine
begruendete `UNASSIGNED`-Entscheidung.

Der Publisher gleicht die Partition mit dem zuletzt veroeffentlichten Stand derselben Version ab
und schreibt Stories, aktuelle Mitgliedschaften, Zuordnungsentscheidungen und Publish-Commit in
einer Transaktion. Erst eine bestandene, dokumentiert freigegebene Promotion macht eine
`SHADOW`-Version zur einzigen `ACTIVE`-Version; eine zuvor aktive Version wird `RETIRED`.
Versionsstatus (`SHADOW`, `ACTIVE`, `RETIRED`) steuern Verarbeitung und Freigabehistorie. Davon
getrennt beschreibt der Story-Zustand (`ACTIVE`, `CLOSED`, `SUPERSEDED`) den Lebenszyklus einer
Story innerhalb ihrer Clustering-Version. Die REST API liest nur nicht abgeloeste Stories und
aktuelle Mitgliedschaften der mit `stories.visible-version` konfigurierten Version und verwendet
dafuer die stabile `public_id`.

Die initialen Clustering-Versionen verwenden `text-embedding-3-small` mit 1536 Dimensionen
und getrennten Zeitfenstern von 24, 48 und 72 Stunden. `effectiveAt` ist der projizierte
Publikationszeitpunkt, ersatzweise `firstSeenAt`. Modell, Dimension und Paarregeln gehoeren
zur gespeicherten Clustering-Version, nicht zur Scheduler-Konfiguration.

## REST API

Die Tabelle nennt die Pfade der Engine. Der Monitor stellt ihnen `/api` voran.

| Methode | Pfad | Zweck |
|---|---|---|
| `GET` | `/articles` | Artikel suchen und paginieren |
| `GET` | `/articles/{id}` | Artikeldetail mit GDELT-Signalen |
| `GET` | `/articles/domains/top` | haeufigste Domains |
| `GET` | `/articles/themes/top` | haeufigste GKG-Themes |
| `GET` | `/articles/extraction/health` | Pipeline- und Extraktionsfehler |
| `GET` | `/stories` | aktuelle Stories stabil sortiert und paginiert |
| `GET` | `/stories/countries` | Laender fuer den Filter |
| `GET` | `/stories/map-positions` | Kartenpositionen unabhaengig von der Listenseite |
| `GET` | `/stories/map-markers` | Markerdaten zu ausgewaehlten Story-IDs |
| `GET` | `/stories/{id}` | Story-Metadaten und aktuelle Mitgliedschaften |

Request-/Response-Vertrag und Tests stehen in der
[`Postman-Collection`](postman/Article-API.postman_collection.json).

## Technologie

- Java 21, Spring Boot und Spring Modulith
- Spring JDBC/JPA, PostgreSQL und Flyway
- Micrometer fuer Job-Metriken
- OpenAI Embeddings API fuer Titel-Embeddings
- Maven Wrapper und Docker Compose
- H2 fuer Tests ohne erforderliche PostgreSQL-Semantik

Live-Ingestion benoetigt Zugriff auf `data.gdeltproject.org`. Ohne `OPENAI_API_KEY` laeuft die
Anwendung weiter; Embedding-Artefakte bleiben `PENDING`.

## Konfiguration und Betrieb

Die Defaults stehen in
[`application.properties`](../engine/src/main/resources/application.properties). Die Praefixe
`gdelt.ingestion.*`, `gdelt.staging.*`, `gdelt.retention.*`, `articles.*`,
`stories.embeddings.*` und `stories.snapshots.*` steuern die jeweiligen Jobs.

Ingestion, Parsing, Retention, Artikel-Extraktion, inkrementelle Embeddings und Snapshots sowie
Embedding-Repair sind standardmaessig aktiv. Die Schalter fuer Story-Jobs sind
`stories.embeddings.incremental.enabled`, `stories.embeddings.repair.enabled`,
`stories.snapshots.incremental.enabled` und `stories.snapshots.backfill.enabled`.
Snapshot-Backfill ist standardmaessig deaktiviert; Payload-Retention betraegt sieben Tage.

```powershell
docker compose up -d
cd engine
.\mvnw.cmd spring-boot:run
```

Die Anwendung startet auf `http://localhost:8080`; PostgreSQL laeuft lokal auf Port `5432`.
Spring Boots Docker-Compose-Integration uebernimmt lokal die Datenbankverbindung aus
[`compose.yaml`](../compose.yaml). Flyway fuehrt beim Start SQL- und Java-Migrationen aus.
Fuer den Betrieb ausserhalb dieser Entwicklungsumgebung muessen Datenbankverbindung und
Zugangsdaten separat konfiguriert werden.

## Entwicklung und Verifikation

Voraussetzungen sind JDK 21 und fuer PostgreSQL-Tests Docker Compose. Maven wird ueber den
Wrapper im Verzeichnis `engine` bereitgestellt; unter Linux/macOS ersetzt `./mvnw` den Windows-Aufruf.

`cd engine` und `.\mvnw.cmd test` fuehren die Unit- und H2-Tests aus. Die vollstaendige Maven-Verifikation
schliesst ueber Failsafe die PostgreSQL-Tests mit Namen `*IT.java` ein:

```powershell
docker compose up -d
cd engine
.\mvnw.cmd verify
```

PostgreSQL-Integrationstests verwenden temporaere Schemas. Die Story-Snapshot-Tests werden
bei nicht erreichbarer Datenbank uebersprungen; ein erfolgreicher Maven-Lauf allein belegt
deshalb nicht, dass diese Tests ausgefuehrt wurden. Ihr Standardziel ist
`jdbc:postgresql://localhost:5432/gne`; Overrides sind `it.postgres.jdbc-url`,
`it.postgres.username` und `it.postgres.password`.

`verify` erzeugt auch das ausfuehrbare Spring-Boot-JAR unter `target`; `package` baut es ohne
Failsafe-Verifikation. Eine produktive Deployment- oder Infrastrukturdefinition ist nicht vorhanden.

Wichtige Einstiegspunkte:

- [`pom.xml`](../engine/pom.xml) - Abhaengigkeiten, Packaging und Testphasen
- [`gdelt`](../engine/src/main/java/com/example/globalnewsenginev1/gdelt) - Import-Pipeline
- [`articles`](../engine/src/main/java/com/example/globalnewsenginev1/articles) - Extraktion und API
- [`stories`](../engine/src/main/java/com/example/globalnewsenginev1/stories) - Embeddings, Partition,
  Publish, Promotion und Story API
- [`SQL-Migrationen`](../engine/src/main/resources/db/migration) und
  [`Java-Migrationen`](../engine/src/main/java/db/migration) - persistiertes Modell und Invarianten
- [`Tests`](../engine/src/test/java) - Parser, API, Migrationen und Story-Verarbeitung

## Leitplanken

- Ein gemeinsames GDELT-Event, Theme, eine Entitaet oder Domain allein begruendet keine Story.
- Clustering-Ergebnisse muessen versioniert, reproduzierbar und auditierbar bleiben.
- Nur die atomare Publish-Stufe darf Stories und Mitgliedschaften materialisieren.
- Eine `SHADOW`-Version wird nur nach bewusster fachlicher Freigabe produktsichtbar.
- Vor kuerzerer Payload-Retention muessen Backup und Reimport geklaert sein.

## Vertiefung

- [`database-overview.md`](database-overview.md) - Beziehungen, Datenansichten und Datenfluss
- [`articles.md`](articles.md) - Artikelmodell und Extraktion
- [`gdelt_events_mentions_gkg_data_model_overview.md`](gdelt_events_mentions_gkg_data_model_overview.md) - GDELT-Fachmodell
- [`stories.md`](stories.md) - fachliche Story-Definition
- [`story-processing-contract.md`](story-processing-contract.md) - Clustering-Vertrag
- [`story-data-model.md`](story-data-model.md) - Story-Schema und Invarianten
- [`operations.md`](operations.md) - Betrieb und Diagnose
