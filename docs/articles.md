# Artikel-Schicht

## Ziel

Die Artikel-Schicht ist der erste Schritt vom GDELT-Import zum produktnahen Modell.
Aus `gdelt_events`, `gdelt_mentions` und `gdelt_gkg` werden deduplizierte Artikel abgeleitet.
Alle drei Quellen sind persistierte Fachzeilen mit derselben stabilen ID wie ihre jeweilige Payload.

Ein Artikel ist in dieser Phase primaer eine kanonische URL mit Metadaten und Signalen aus GDELT.
Fulltext-Crawling, Embeddings, LLM-Zusammenfassungen und Story-Clustering kommen spaeter.

## Rolle im Zielbild

```text
GDELT-Fachzeilen
-> Artikel
-> Stories
-> Topics
-> Themes
```

GDELT liefert die Signale. Die Artikel-Schicht bildet daraus stabile, deduplizierte Einheiten,
auf denen spaeter Stories aufgebaut werden.

## Datenmodell

### `articles`

```text
id
canonical_url
url_hash
domain
first_seen_at
created_at
updated_at
```

`canonical_url` ist die normalisierte URL. `url_hash` ist ein SHA-256-Hash der kanonischen URL
und dient als Unique Key fuer idempotente Upserts. `first_seen_at` ist der frueheste
`source_timestamp` aller Signale zu diesem Artikel.

GKG-Metadaten werden nicht am Artikel dupliziert. Die Article API projiziert `title` und
`titleSource` aus dem fruehesten nicht leeren GKG-Record nach `source_timestamp` und `id`.

### Artikelzuordnung der Fachmodelle

```text
gdelt_events.article_id   nullable -> articles.id
gdelt_mentions.article_id nullable -> articles.id
gdelt_gkg.article_id      nullable -> articles.id
```

`articles` bleibt dedupliziert und stabil. Alle drei Fachmodelle speichern ihre Zuordnung direkt;
mehrere Fachzeilen duerfen auf denselben Artikel zeigen. In der REST-Projektion entsprechen `id`
und `sourceId` jeweils der stabilen Fachzeilen-ID:

```text
EVENTS   -> gdelt_events.id
MENTIONS -> gdelt_mentions.id
GKG      -> gdelt_gkg.id
```

Die Signalidentitaet ist das Paar `(signalType, sourceId)`, weil IDs nur innerhalb eines
Fachmodells eindeutig sind. Eine Fachzeile gilt als bearbeitet, sobald `article_id` gesetzt ist
oder ein passender Eintrag in `article_extraction_errors` existiert.

### `gdelt_gkg`

Jede erfolgreich geparste GKG-Payload wird als eigene Fachzeile mit stabiler `id`, nullable
`article_id`, Zeitstempel,
Dokumentkennung, Seitentitel, nullablem `page_precise_pub_timestamp`, normalisierten Mehrfachwerten
und Tone persistiert. Mehrere
GKG-Analysen desselben Artikels bleiben getrennt. `gdelt_gkg.id` entspricht
`gdelt_gkg_payloads.id`; dadurch sind Neuimport, Parsing und Retry idempotent.

Die unveraenderte Quellzeile bleibt in `gdelt_gkg_payloads.raw_tsv` bis zum Ablauf der
konfigurierten Payload-Retention erhalten. Danach darf sie nur geloescht werden, wenn die
erfolgreich verarbeitete Fachzeile mit derselben ID existiert. Das Fachmodell speichert Themes,
Personen und Organisationen als Arrays, Orte als typisierte JSON-Liste und Tone in einzelnen
Messfeldern. Es enthaelt keine zusaetzlichen Rohkopien dieser Werte; `raw_tsv` in der Payload-Tabelle
ist bis zum Retention-Ablauf die einzige unveraenderte Rohdatenquelle. Die API projiziert
GKG-Records weiterhin als Signale.

### `article_extraction_errors`

```text
id
signal_type        EVENTS | MENTIONS | GKG
source_id
source_timestamp
raw_url nullable
error_code
error_message
created_at
```

Fehler in dieser Tabelle bedeuten: Die Fachzeile war gueltig, konnte aber nicht in einen
Artikel ueberfuehrt werden, zum Beispiel wegen einer leeren oder ungueltigen URL.
Auch hier verhindert ein Unique Key auf `(signal_type, source_id)` doppelte Fehlerzeilen bei
erneuten Job-Laeufen.

Parsing- und Normalisierungsfehler vor der Article-Extraktion werden getrennt in
`gdelt_processing_errors` geführt. Jeder fehlgeschlagene Versuch besitzt eine eigene Zeile; ein
späterer Erfolg markiert offene Versuche über `resolved_at`, ohne die Historie zu löschen. Die
Health-Ausgabe zählt unter `extractionErrors` weiterhin Article-Extraction-Fehler und zusätzlich
offene GDELT-Processing-Fehler, ohne die bestehende REST-Struktur zu verändern.

## URL-Normalisierung

Eine Komponente `ArticleUrlNormalizer` normalisiert URLs vor dem Upsert.

Regeln fuer die erste Version:

```text
- trimmen
- Fragment entfernen (#...)
- Tracking-Parameter entfernen (utm_*, fbclid, gclid)
- Host lowercase
- Query-Parameter stabil sortieren
- leere Query entfernen
- Default-Ports entfernen (:80 fuer http, :443 fuer https)
- trailing slash am Pfad konservativ normalisieren
- http und https zunaechst nicht aggressiv mergen
- nur http und https akzeptieren
```

Die letzte Regel verhindert falsche Deduplikate. Eine staerkere Normalisierung kann spaeter
nachgezogen werden, wenn reale Daten zeigen, welche Domains sich sicher zusammenfuehren lassen.

## Quellenmatrix fuer Enrichment

Die strukturierten Fachfelder liefern URLs, Beobachtungszeitpunkte und Signale. Die vollstaendig
gespeicherten GKG-Rohzeilen enthalten darueber hinaus in Feld 27 (`V2EXTRASXML`) nahezu immer einen
`PAGE_TITLE` und optional weitere Seitenmetadaten. Details und Messwerte stehen in
`docs/analysis/ART-011-gkg-xml-extras.md`. Signalzeiten werden nicht als Publikationszeitpunkt
umgedeutet.

| Zielfeld | GDELT-Quelle | Crawler-Quelle | Prioritaet und Konfliktregel |
|---|---|---|---|
| `canonicalUrl` | `source_url`, `mention_identifier`, `document_identifier` | finale URL nur fuer relative Verweise | bestehende Artikelidentitaet gewinnt |
| `domain` | aus kanonischer URL | keine | bestehender Artikelwert gewinnt |
| `title` | GKG-Feld 27: `PAGE_TITLE` | spaeter optional | GDELT nach HTML-Dekodierung ist primaer |
| `publishedAt` | GKG-Feld 27: strikt validiertes `PAGE_PRECISEPUBTIMESTAMP` in UTC | spaeter optional | fruehester GKG-Record mit gueltigem Kandidaten gewinnt |
| `language` | kein derzeit persistiertes Feld | spaeter optional | noch nicht verfuegbar |
| `mainImageUrl` | nicht nachgewiesen | spaeter optional | noch nicht verfuegbar |
| `extractedText` | keines | spaeter optional | noch nicht verfuegbar |

`themes`, `persons`, `organizations`, `locations` und `tone` bleiben am GKG-Record. Ein externer
Crawler ist aktuell nicht aktiv und wird erst bei nachgewiesenem Bedarf wieder eingefuehrt.
Leere, fehlende und defekte `PAGE_TITLE`-Tags ergeben keinen Titel und blockieren die anderen
GKG-Felder nicht. Bei Wiederholungen wird der erste nicht leere, korrekt geschlossene Titel
verwendet. `PAGE_PRECISEPUBTIMESTAMP` wird am GKG-Record persistiert und als nullable
`publishedAt` mit Quelle `GKG_PAGE_PRECISE_PUB_TIMESTAMP` ueber die Article API projiziert.
Ungueltige sowie mehr als 15 Minuten nach `document_date` liegende Werte werden verworfen.
`PAGE_AUTHORS` wird bewusst noch nicht persistiert; ein normalisiertes Autorenmodell muss separat
geklaert werden.

Migration V18 fuehrt die historischen Raw-, Staging- und Record-Tabellen in
`gdelt_gkg_payloads` und `gdelt_gkg` zusammen. Der Parser schreibt geparste und normalisierte
Werte direkt in die Fachzeile; die Article-Extraktion setzt anschliessend nur `article_id`.

## Article-Extractor-Job

Der Job verarbeitet erfolgreich geparste GDELT-Fachzeilen und erzeugt Artikel plus Signale.

```text
GDELT-Fachzeilen
-> URL extrahieren
-> canonical URL berechnen
-> article upsert
-> article_id an der jeweiligen Fachzeile setzen
```

Quellen:

```text
gdelt_events.source_url
gdelt_mentions.mention_identifier
gdelt_gkg.document_identifier
```

Der Job muss idempotent sein. Ein zweiter Lauf ueber dieselben Fachzeilen darf keine
doppelten Artikel oder Signale erzeugen.

## Tests

Die erste Testabdeckung soll diese Faelle pruefen:

```text
- gleiche URL mit utm_* Parametern wird ein Artikel
- Event, Mention und GKG zur gleichen URL erzeugen einen Artikel mit mehreren Signalen
- mehrere Mention-Zeilen zur gleichen URL erzeugen mehrere Signale am selben Artikel
- zweiter Lauf erzeugt keine Duplikate
- leere oder kaputte URLs werden in `article_extraction_errors` protokolliert
```

## Minimaler Nutzen

Nach der Persistenzschicht soll eine einfache Query- oder API-Schicht folgen:

```text
- latest articles by first_seen_at
- article detail with signals
- top domains
- top themes from article signals
```

## Bewusst spaeter

Diese Themen gehoeren nicht in die erste Artikel-Iteration:

```text
- Fulltext-Crawling
- Embeddings
- LLM-Summaries
- Story-Clustering
- Topic- und Theme-Aggregation
```

## Externes Article Enrichment

Das fruehere Crawler-Zielmodell mit der Tabelle `article_enrichments` wurde nach der Analyse realer
GKG-Rohdaten verworfen. Migration V5 dokumentiert die historische Einfuehrung; Migration V6
entfernt die Tabelle wieder. Es gibt derzeit weder Enrichment-Queue noch Crawl-Statusmodell.

Die bereits importierten GKG-Seitenmetadaten werden stattdessen direkt dem Artikelmodell
zugeordnet. Ein externer Crawler wird erst bei einem konkret nachgewiesenen Bedarf
fuer Volltext, Hauptbild, Sprache oder Qualitaetsvalidierung neu entworfen. Dabei wird kein altes
Schema vorsorglich beibehalten.

Weitere geplante Arbeiten werden im Linear-Team `Sentinel GEM` gepflegt.

## Naechster Implementierungsschritt

```text
1. Migration V3__create_articles.sql anlegen
2. ArticleUrlNormalizer implementieren
3. Tests fuer URL-Normalisierung schreiben
4. Article-Extractor-Service mit idempotenten Upserts bauen
5. Service-Tests fuer Artikel, Signale und Extraction-Errors ergaenzen
```


## Sieben-Tage-Verfuegbarkeit

Artikel werden anhand ihres festen `first_seen_at` fuer 168 Stunden angeboten;
spaetere Updates erneuern diese Frist nicht. Listen, Detailzugriff und Aggregate
blenden abgelaufene Artikel bereits vor der physischen Bereinigung aus. Ein
abgelaufener Detaildatensatz liefert wie ein unbekannter Artikel HTTP 404.
Explizite Artikel-/Story-Zeitgrenzen ausserhalb des Fensters liefern HTTP 400.
`X-Data-Available-From`, `X-Data-Available-To` und
`X-Data-Retention-Hours: 168` nennen die serverseitigen Grenzen jeder Antwort.

Story-Listen und Karten akzeptieren alternativ `hours=1..168` ohne `from/to`;
die Grenzen werden aus der Serverzeit berechnet. Gemischte Stories zeigen nur
verbleibende Mitglieder; ist der Vertreter abgelaufen, wird ein verfuegbarer
Vertreter verwendet. Die Explorer-Zeitraeume sind `24h` und `7d`; `30d` und
`all` werden mit HTTP 400 abgelehnt. Die Oberflaeche bietet nur verfuegbare Zeitraeume.


Solange eine gemischte Story noch abgelaufene aktuelle Mitglieder besitzt, werden
zwischengespeicherte Ortsbelege nicht als aktuelle Evidenz angeboten: Die Story
bleibt mit ihren verbleibenden Mitgliedern sichtbar, ist jedoch voruebergehend
ohne Ort und erscheint nicht auf der Karte oder in Laenderfiltern. Erst die
Bereinigung berechnet Ortsbelege aus den verbleibenden Mitgliedern neu. Dieser
Wartungszwischenstand verhindert, dass Koordinaten oder Konfidenzen allein aus
abgelaufenen Artikeln weiter angezeigt werden.
