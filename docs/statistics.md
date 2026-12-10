# Statistik

Der Monitor zeigt die Übersicht direkt unter `/statistics` (lokal
`http://localhost:5173/statistics`). Es gibt keinen zusätzlichen Menüeintrag.
Die Seite verwendet `GET /api/statistics`; der Monitor-Proxy leitet dies an
`GET /statistics` der Engine weiter.

## REST-Vertrag

`GET /statistics?from=2026-11-17T00:00:00Z&to=2026-11-18T00:00:00Z`

Alternativ: `GET /statistics?hours=24`, mit ganzzahligem `hours` von 1 bis 168,
ausschließlich ohne `from` oder `to`. Beide Grenzen werden dann aus der
Serverzeit berechnet; der Monitor nutzt diese Variante, damit die Rechneruhr
des Browsers keinen Einfluss auf den Zeitraum hat.

`from` und `to` sind optionale ISO-8601-Zeitpunkte mit Zeitzone. Ohne `to`
gilt die aktuelle Serverzeit, ohne `from` gelten die letzten 24 Stunden vor
`to`. Der Zeitraum ist halboffen `[from, to)`, auf die letzten sieben Tage (168 Stunden) begrenzt und darf
nicht in der Zukunft oder vor 1970 liegen. Andere Parameter und ungültige Grenzen ergeben
HTTP 400 mit `{ "code": "invalid_request", "message": "…" }`.

Alle Antworten nennen das serverseitige Verfuegbarkeitsfenster in
`X-Data-Available-From`, `X-Data-Available-To` und `X-Data-Retention-Hours: 168`.
Explizite Intervalle vor dieser Grenze (auch teilweise) liefern HTTP 400;
aeltere Historie ist nicht mehr Bestandteil des Produkts. Verarbeitete Artikelzahlen
schneiden archivierte Snapshot-ID-Mengen mit den noch verfuegbaren Artikeln nach
`first_seen_at`; bereits abgelaufene IDs zaehlen nicht erneut mit.

HTTP 200 liefert:

- `generatedAt`: Zeitpunkt der Abfrage; keine zugesicherte Aktualität der
  vorgelagerten GDELT-Quelle.
- `period`: die tatsächlich verwendeten Grenzen `from` und `to`.
- `visibleVersion`: konfigurierte, im Monitor sichtbare Clustering-Version.
- `visibleVersionStatus`: Status dieser Version (`ACTIVE`, `SHADOW`, `RETIRED`)
  oder `null`, falls sie nicht vorhanden ist; in diesem Fall fehlen die
  versionsabhängigen Kennzahlen ausdrücklich statt einen Nullbestand zu melden.
- `metrics`: Kennzahlen mit stabiler `id`, `group`, `label`, `value`, `unit`,
  `scope`, `definition`, `from`, `to` und `unavailableReason`.
- `recentRuns`: jüngste Import- und Story-Läufe im Bezugszeitraum mit
  `kind`, `status`, `startedAt` und optionalem `completedAt`.
- `operations`: separat im Hintergrund erfasste Betriebsmessungen; der
  Statistikabruf führt dafür keine weiteren Datenbank- oder Dateisystemabfragen aus.

`scope` unterscheidet `INVENTORY` (aktuell persistierter Bestand unabhaengig vom
gewaehlten Zeitraum; bis zur Bereinigung kann er bereits abgelaufene Datensaetze
oder Ortsbelege enthalten), `PERIOD` (aus den noch vorhandenen Daten berechnete
Werte mit den angegebenen Zeitgrenzen, keine dauerhaft gespeicherte
Aktivitaetshistorie) und `RUNTIME` (Zaehler dieser Engine-Instanz seit Beginn der
Erfassung). Bedeutung und maßgebliche Zeitspalte stehen in `definition`.
Einheiten werden mitgeliefert. `value: null` bedeutet fehlende Messwerte,
niemals Nullverbrauch; `unavailableReason` erklärt den Grund.

HTTP 503 mit `{ "code": "statistics_unavailable", "message": "…" }`
bedeutet einen Datenbank-/Ladefehler oder ein ausgeschöpftes Zeitbudget. Die API liefert dann keine scheinbar
leeren Statistiken. HTTP-Antworten werden nicht zwischengespeichert.

Die drei Payload-Bestaende werden innerhalb derselben lesenden Transaktion
getrennt gezaehlt. Dadurch halten ihre parallelen Hash-Antijoins nicht gleichzeitig
den begrenzten PostgreSQL-Shared-Memory-Bereich belegt. Kennzahlen und konsistenter
Datenbankstand bleiben unveraendert.

Eine Anfrage besitzt ein Gesamtbudget von 45 Sekunden, unterhalb der
60-Sekunden-Gatewayfrist. Bei Ablauf oder einem vom Servlet-Container erkannten
Abbruch werden nur die JDBC-Statements dieser Anfrage abgebrochen; ihre
lesende Transaktion wird zurückgerollt und die Verbindung freigegeben.
Ein stiller Verbindungsabbruch ist vor dem nächsten Netzwerkzugriff nicht immer
erkennbar und bleibt durch dasselbe Gesamtbudget begrenzt.

## Messgrenzen

Story-Bestand und Story-Verarbeitung beziehen sich auf die sichtbare Version;
historische und Shadow-Versionen werden nicht zusammengezählt. Import- und
Artikelbestand sowie Provider-Laufzeitzähler gelten systemweit. Quellen
bezeichnet unterschiedliche Artikel-Domains, keine redaktionell bereinigten
Medienorganisationen. Story-Größen beziehen sich auf aktuelle Mitgliedschaften.
Fuer `processedArticles` werden die exakten Artikelmengen der passenden erfolgreichen
Snapshots vereinigt und anschliessend mit den noch vorhandenen Artikeln geschnitten,
deren `first_seen_at` im aktuellen Sieben-Tage-Fenster liegt. Ueberlappende Snapshots
zaehlen denselben verfuegbaren Artikel nur einmal. Bereits abgelaufene oder geloeschte
Artikel zaehlen auch dann nicht mit, wenn ihre ID noch in einer Snapshot-Menge steht.
`processingThroughput` teilt genau diese eingeschraenkte Anzahl durch die Stunden des
gewaehlten Zeitraums; es ist keine unveraenderliche historische Aktivitaetsrate.

Importdateien speichern den letzten Versuch; erneute Versuche überschreiben
dessen Status und Zeitstempel. Die Übersicht ist kein vollständiges
Importversuchsarchiv. Verarbeitete Artikel im Zeitraum sind unterschiedliche
noch verfuegbare Artikel aus Snapshots erfolgreicher Clustering-Laeufe mit Abschluss
im Zeitraum, keine Aussage ueber deren erstmalige Verarbeitung. `incomingArticles`
zaehlt noch vorhandene Artikel nach `created_at` im Abfragezeitraum und zusaetzlich
nur bei `first_seen_at` innerhalb des aktuellen Sieben-Tage-Fensters. Derselbe
zulaessige Zeitraum kann nach weiterer Bereinigung andere Werte liefern; ein
dauerhaftes Aktivitaetsarchiv wird nicht zugesichert. Intervalle vor dem aktuellen
Verfuegbarkeitsfenster, auch teilweise ueberlappende, werden mit HTTP 400 abgelehnt. Laufzeiten werden aus
gespeicherten Start- und Abschlusszeitpunkten beziehungsweise vorhandenen
Provider-Latenzmessungen berechnet.

Migration V44 ergänzt unveränderliche, versionierte Roaring64-Artikelmengen je
Snapshot. Neue Snapshots bereiten diese Mengen in derselben Freeze-Transaktion vor;
ein begrenzter Hintergrundlauf ergänzt vorhandene erfolgreiche Snapshots. Die
Statistik lädt fertige Mengen in Gruppen von 32 Snapshots und vereinigt sie exakt
im Arbeitsspeicher. Prüfsumme und Formatversion verhindern, dass beschädigte Daten
als gültiger Nullbestand erscheinen. Vollständige Mengen brauchen keine Zugriffe
auf die umfangreiche Mitglieds- oder Archivhistorie.

Während der Nachbereitung verwendet ein noch unvollständiger Snapshot weiterhin
den exakten bisherigen Pfad: ein vorhandenes Archiv ist maßgeblich, auch bei
teilweiser Kompaktierung; andernfalls werden die Mitglieder über ihren Index
gelesen. Teilmengen werden nie als vollständige Statistik verwendet. Auswahl nach
sichtbarer Version, erfolgreichem Lauf und dessen Abschluss im halboffenen
Zeitraum sowie das gemeinsame Zeitbudget bleiben unverändert.

Tokenverbrauch stammt aus `usage.total_tokens` der Embedding-Antwort und wird
einmal je Provider-Antwort erfasst, auch bei Batch-Aufrufen. Erfassung beginnt
mit diesem Softwarestand und der jeweiligen Engine-Instanz; es gibt keine
historische Rekonstruktion und keine Persistenz über Neustarts. Fehlt für einen
Aufruf eine verwendbare Usage-Angabe (auch bei Fehlern oder laufenden Aufrufen),
ist der Gesamtverbrauch unbekannt. Ein Neustart setzt die Laufzeitzähler zurück.
Kosten bleiben ohne einen hinterlegten, nachvollziehbaren Tarif unbekannt;
es wird keine kostenlose Nutzung suggeriert.

Der Monitor erlaubt Zeitraumwechsel und manuelles Aktualisieren; Ladefehler,
fehlende Werte und leere Laufhistorien werden getrennt dargestellt.
Die Postman-Sammlung `docs/postman/Statistics-API.postman_collection.json`
enthält Vertragsprüfungen für HTTP 200, 400 und einen optionalen 503-Test
gegen eine gezielt nicht verfügbare Testdatenbank.

## Speicher, Bereinigung und Aktualität

`operations` enthält `measuredAt`, `lastAttemptAt`, `unavailableReason`, `stale`,
`metrics`, `storageHistory` und `cleanups`. Der eigene Scheduler misst standardmäßig
alle fünf Minuten, erstmals fünf Sekunden nach dem Start. Jede Datenbankprobe hat
ein eigenes Transaktions- und Abfragelimit von zwei Sekunden. Fehler einzelner
Messquellen ergeben fehlende Werte mit Begründung; die übrigen Quellen und die
bisherigen Statistiken bleiben verfügbar. Der Stand ist nach 15 Minuten veraltet.
Vor der ersten Messung sind Messzeitpunkt und Werte unbekannt. Bei einem Fehler
der Messwertspeicherung bleibt der letzte verfügbare Stand mit Fehlerhinweis sichtbar.

Die Betriebskennzahlen verwenden dieselbe `Metric`-Struktur mit `scope: INVENTORY`.
`to` bezeichnet ihren eigenen Messzeitpunkt, unabhängig vom ausgewählten Zeitraum.
`group: storage` enthält physische Datenbank- und Datenträgergrößen in Bytes bzw.
Prozent; der Monitor formatiert Bytes mit binären Einheiten (KiB, MiB, GiB).
`group: freshness` enthält das Alter des letzten erfolgreichen Imports und
Story-Laufs in Sekunden zum Messzeitpunkt; `from` nennt den Abschlusszeitpunkt.
Die Story-Aktualität gilt ausschließlich für die sichtbare ACTIVE-Version.
Fehlende frühere Läufe werden nicht als Alter null dargestellt.

Die Datenbankgröße gilt für die verbundene Datenbank. Die Aufteilung in
Tabellendaten einschließlich TOAST, Tabellen- und TOAST-Indizes und Datenbank-Rest
bildet eine Sicht; die fachlichen Kategorien GDELT, Artikel/Inputs, Embeddings,
Stories/Snapshots und weitere Daten bilden eine zweite Sicht auf dieselbe Größe.
Diese beiden Aufteilungen dürfen nicht addiert werden. Jede Nutzertabelle wird
genau einmal berücksichtigt, TOAST-Relationen nicht nochmals als eigene Tabelle.
Systemkataloge, Sequenzen und andere Dateien bleiben im Restanteil nachvollziehbar.
Parallele Schreibvorgänge können die physischen Größen während der Messung ändern;
eine rechnerisch negative Restgröße wird deshalb als unbekannt ausgewiesen.

`storageHistory` enthält Messzeitpunkte und nullable `databaseBytes`,
`diskTotalBytes`, `diskUsedBytes`, `diskAvailableBytes`. Migration V47 speichert
Messstände in `statistics_samples`, löscht bei jeder erfolgreichen Speicherung
Einträge vor dem Sieben-Tage-Fenster und übernimmt vorhandene Messpunkte nach
Neustarts. Die API schneidet alte Historienpunkte auch bei ausgefallener Erfassung
am aktuellen Fenster ab. Es gibt keine Rückrechnung vor Beginn der Erfassung.
Diagrammlinien bleiben bei fehlenden Werten oder Lücken über 15 Minuten offen;
die Tabelle nennt alle vorhandenen Messwerte.

`cleanups` unterscheidet den konfigurierten Aktivierungszustand, den Messzeitpunkt,
den letzten gespeicherten Erfolg (`lastSuccessAt`), bereinigungsfähige
(`eligible`) und geschützte (`protectedRows`) Datensätze sowie begrenzte
Messungen (`capped`). Einheit, Auswahl und Schutzgründe stehen in `definition`.
Begrenzte Zählungen sind Untergrenzen, keine exakten Gesamtrückstände. Ein
erfolgreicher Lauf bedeutet einen fehlerfrei abgeschlossenen begrenzten
Jobdurchlauf einschließlich Leerlauf, keine Zusicherung eines leeren Rückstands.
Erfolge stehen dauerhaft in `statistics_cleanup_runs`; fehlende frühere
Erfassungen werden nicht rekonstruiert. Gelöschte Zeilen und innerhalb PostgreSQL
wiederverwendbarer Platz bedeuten keine physische Rückgabe an das Dateisystem.

### Datenträger-Messpfad

`statistics.database-disk-path` / `STATISTICS_DATABASE_DISK_PATH` muss ausdrücklich
auf das Dateisystem der PostgreSQL-Daten zeigen. Ohne Pfad oder bei fehlenden
Rechten sind Datenträgerwerte unbekannt; das Engine-Dateisystem wird nie als Ersatz
verwendet. Compose bindet dafür das PostgreSQL-Volume zusätzlich **nur lesbar**
unter `/var/lib/sentinel-postgres` in die Engine ein. Außerhalb von Compose ist ein
entsprechender lesender Mount bzw. ein bestätigter Pfad auf demselben Datenträger
einzurichten. Bei einer entfernten Datenbank ist ein lokaler Engine-Pfad ungeeignet.
Die Messung meldet das gesamte Dateisystem einschließlich anderer Dateien;
verfügbarer Platz bezeichnet den für den Messprozess nutzbaren Platz und kann
wegen reservierter Blöcke von Gesamtkapazität minus Belegung abweichen.
