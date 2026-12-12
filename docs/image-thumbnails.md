# Karten-Vorschaubilder

Kartenmarker und Cluster verwenden artikelgebundene Vorschaubilder aus der Engine.
Die Bildfläche ist 76 × 44 CSS-Pixel groß; die Vorschau hat höchstens 152 × 88
Pixel und behält den zentrierten Cover-Ausschnitt bei. Kleine Ausgangsbilder
werden nicht vergrößert. Die Story-Liste und die Detailansicht behalten ihre
bisherigen Originalbild-URLs.

Die Engine erzeugt komprimierte JPEGs mit der vorhandenen Java-Bildverarbeitung.
Das vermeidet eine zusätzliche native WebP-Laufzeit. Der frühere WebP-Versuch mit
durchschnittlich 3,2 KB pro Bild ist deshalb keine Messung dieser Implementierung.
WebP-Quellen werden mit dem Java-ImageIO-Plugin von
[TwelveMonkeys](https://github.com/haraldk/TwelveMonkeys) gelesen. AVIF wird nicht
dekodiert und führt zum Platzhalter. Der Download fordert JPEG, PNG, WebP oder
GIF an, sodass Quellen mit Formataushandlung ein unterstütztes Format liefern können.

## Abruf und Wiederverwendung

`GET /stories/map-markers?ids=…` liefert weiterhin `id`, `title` und `imageUrl`.
`imageUrl` ist entweder `null` oder eine relative Monitor-URL der Form
`/api/articles/{id}/thumbnail?v={SHA256}`. Der Monitor lädt für Kartenmarker nur
solche Vorschau-URLs; er weicht bei Fehlern auf den vorhandenen Platzhalter aus.

Die Engine stellt `GET /articles/{id}/thumbnail?v={SHA256}` bereit. Die Version
identifiziert Bildquelle und Verarbeitungsversion. Eine geänderte Bildquelle
führt damit zu einer anderen URL. Verschiedene Artikel mit derselben Quelle
teilen sich dieselbe gespeicherte Bilddatei.

| Status | Bedeutung |
|---|---|
| 200 | JPEG-Vorschau; ETag und `Cache-Control: public, max-age=86400` |
| 304 | Passender `If-None-Match`; keine erneute Übertragung der Bilddatei |
| 400 | Ungültige Artikel-ID oder fehlende/ungültige Bildversion |
| 404 | Artikel nicht mehr verfügbar, Bild fehlt oder Bildversion ist veraltet |
| 502 | Quelle oder Verarbeitung momentan nicht verfügbar |

Der Abruf prüft die Artikelverfügbarkeit auch bei vorhandener Cachedatei.
Originalbilder werden nur für die Erzeugung heruntergeladen und nicht dauerhaft
abgelegt. Nicht vorbereitete Quellen können beim ersten Abruf länger dauern. Nachfolgende Abrufe nutzen
den Dateicache und zusätzlich den Browsercache. Ein Browser kann eine bereits
geladene Vorschau bis zum Ablauf seiner Cachefrist noch lokal besitzen.

Fehlgeschlagene Downloads oder Bilddekodierungen werden für 30 Sekunden im
Arbeitsspeicher gemerkt. Wiederholte Abrufe derselben Quelle liefern währenddessen
weiterhin 502, ohne erneut einen externen Download oder eine Dekodierung zu starten.
Der Fehlercache enthält höchstens 1.024 Quellen und verdrängt danach den ältesten
Eintrag; er wird nicht auf Platte gespeichert. Nach Fristablauf ist ein neuer
Versuch möglich. Volle Warteschlangen, fehlende Erzeugungsplätze und lokale
Dateicache-Fehler werden nicht als Quellenfehler gespeichert.

## Speicher und Bereinigung

| Einstellung | Standard | Zweck |
|---|---|---|
| `images.thumbnails.directory` | `./data/thumbnails` | Beschreibbares Verzeichnis für Vorschauen und Quellenmetadaten |
| `images.thumbnails.max-bytes` | `1000000000` | Obergrenze des Dateicaches einschließlich Quellenmetadaten |
| `images.thumbnails.cleanup-initial-delay` | `PT2M` | Verzögerung bis zur ersten Bereinigung |
| `images.thumbnails.cleanup-interval` | `PT5M` | Abstand zwischen Bereinigungsläufen |
| `images.thumbnails.prepare-initial-delay` | `PT30S` | Beginn der unabhängigen Vorbereitung |
| `images.thumbnails.prepare.enabled` | `true` | Vorbereitung unabhängig vom öffentlichen Abruf abschaltbar |
| `images.thumbnails.prepare-interval` | `PT30S` | Pause zwischen Vorbereitungsläufen |
| `images.thumbnails.prepare-batch-size` | `4` | Höchstens so viele ungecachte Quellen pro Lauf versuchen |
| `images.thumbnails.prepare-budget` | `PT12S` | Zeitbudget zum Start weiterer Vorbereitungen |

Die Vorbereitung läuft außerhalb der Story-Veröffentlichung und ohne Seitenbesuch.
Sie betrachtet bis zu 100 hoch priorisierte, nicht supersedierte Stories aktiver
Versionen mit aufbewahrtem Vertreter und Bildquelle. Innerhalb dieser Auswahl
rotiert sie, damit defekte Quellen spätere Bilder nicht dauerhaft verdrängen.
Bereits vorbereitete oder gemeinsam genutzte Quellen werden übersprungen.
Der einzelne Hintergrundworker nutzt dieselben zwei Erzeugungsplätze und stellt
sich bei ausgelasteter Erzeugung nicht in die Warteschlange der Browserabrufe.
Das Zeitbudget gilt zwischen Arbeitsschritten; ein bereits gestarteter Download
darf bis zu seinem bestehenden Zehn-Sekunden-Limit abschließen. Die Auswahlabfrage
hat ein Zwei-Sekunden-Limit. Es werden weder alle Bilder noch nur aktuell sichtbare
Kartenausschnitte vorab erzeugt.

Quellenänderungen und abgelaufene Artikel werden nach der Vorbereitung erneut
geprüft. Die unveränderten Verfügbarkeits- und Versionsprüfungen im öffentlichen
Bildabruf bleiben maßgeblich; eine vorbereitete Datei umgeht sie nicht.

Die regelmäßige Bereinigung entfernt Vorschauen, sobald kein aufbewahrter Artikel
mehr auf ihre Bildquelle verweist. Eine von mehreren Artikeln verwendete Quelle
bleibt erhalten, bis die letzte Referenz wegfällt. Auch logisch aus dem
Sieben-Tage-Fenster gefallene Artikel halten keine Vorschau dauerhaft am Leben.
Die Speicherobergrenze gilt zusätzlich; verdrängte Vorschauen können bei Bedarf
neu erzeugt werden. Der Cache ist kein langfristiges Bildarchiv und braucht kein
Backup. Ein eigenes persistentes Volume verhindert unnötige Neuerzeugung nach
Containerwechseln.

Externe Downloads werden auf öffentliche HTTP-/HTTPS-Ziele beschränkt und nach
Zeit, Datenmenge und Bildgröße begrenzt. Die Erzeugung läuft mit begrenzter
Parallelität. Fehler dürfen Karte, Story-Auswahl und Cluster-Zoom nicht blockieren.
Die Grenzen sind 8 MiB je Download, 20 Millionen Quellpixel, zwei gleichzeitige
Erzeugungen und höchstens 64 angenommene unterschiedliche Quellen. Die Wartezeit
auf einen Erzeugungsplatz beträgt höchstens zehn Sekunden; für den Download gelten
weitere zehn Sekunden und für DNS-Auflösung zwei Sekunden je Versuch. Redirects
werden erneut geprüft und die validierten IP-Adressen direkt für den Verbindungsaufbau
verwendet. Eine überlastete oder fehlerhafte Erzeugung liefert 502 ohne HTTP-Caching.

## Prüfung

`ArticleThumbnailPostgresIT` prüft die SQL-Abfragen einschließlich JDBC-Arraybindung,
Bildabruf und Versionswechsel gegen echtes PostgreSQL. Die echte Artikelbereinigung
muss eine gemeinsam verwendete Cachedatei bis zur letzten Artikelreferenz erhalten
und danach entfernen. Jeder Test verwendet ein eigenes Schema mit den regulären
Flyway-Migrationen und entfernt es anschließend; externe Bilddownloads sind durch
eine feste lokale Bildfixture ersetzt.

Aus dem Verzeichnis `engine` gegen eine separate lokale Testdatenbank ausführen:

```powershell
.\mvnw.cmd '-Dtest=ArticleThumbnailPostgresIT' '-Dit.postgres.jdbc-url=jdbc:postgresql://127.0.0.1:55417/gem117_test' '-Dit.postgres.username=gem117_test' '-Dit.postgres.password=gem117_test' test
```

Die Postman-Sammlung `docs/postman/Article-API.postman_collection.json` prüft den
Markervertrag sowie 200, 304, 400, 404 und mit passender Fehlerfixture 502.
Die Anfrage „Kartenmetadaten fuer angeforderte IDs“ übernimmt die erste verfügbare
Vorschau in `thumbnailPath`; positive Bildtests werden ohne diese Fixture explizit
übersprungen. Für 502 ist `thumbnailUnavailablePath` auf eine aktuelle URL zu
setzen, deren Quelle nicht erreichbar oder nicht verarbeitbar ist. Für eine
Löschprüfung die alte Vorschau-URL festhalten, den letzten referenzierenden Artikel
entfernen und 404 sowie nach dem nächsten Bereinigungslauf die entfernte Datei
prüfen. Die Detailansicht muss weiterhin die externe Originalquelle verwenden.

Die [Messung mit echten Nachrichtenbildern](performance/GEM-117-thumbnail-measurement.md)
belegt für 19 unterstützte Quellen durchschnittlich 4,9 KB je JPEG-Vorschau und
98,15 % weniger Bilddaten. Fünf weitere Quellen nutzten den Platzhalter
(drei AVIF, zwei über der Pixelgrenze). Die Messung umfasst vorab erzeugte Vorschauen,
keine kalten Downloads im Produktionsbetrieb.
