# GEM-117: Produktionsvorschauen mit echten Nachrichtenbildern

Gemessen am 11. Dezember 2026. Die verwendeten JPEGs stammen aus der tatsächlichen
`ThumbnailRenderer.render(byte[])`-Implementierung, einschließlich des
TwelveMonkeys-WebP-Decoders. Keine externen Quellen wurden während des Versuchs
kontaktiert; die Originaldateien aus dem archivierten Versuch vom 19. November
blieben unverändert.

## Stichprobe und Grenzen

Der unveränderte Bestand enthält 24 echte Nachrichtenbilder. **19 wurden
erfolgreich verarbeitet; fünf endeten im vorgesehenen Platzhalterpfad:**

- `09.avif`, `12.avif`, `14.avif`: AVIF wird vom serverseitigen Decoder nicht
  unterstützt. Der Downloader fordert unterstützte Formate an; diese eingefrorenen
  AVIF-Dateien werden für den Versuch nicht neu ausgehandelt oder ausgetauscht.
- `02.jpg`, `24.webp`: Abmessungen überschreiten die Grenze von 20 Millionen
  Quellpixeln. Auch ein vom Browser darstellbares Original kann deshalb zum
  Platzhalter werden.

Der Ladezeitvergleich verwendet ausschließlich dieselben 19 erfolgreich
verarbeiteten Bilder in beiden Varianten. Die ausgeschlossenen fünf Bilder
werden weder als eingesparte Bytes noch als schnellere Bildanzeige gewertet.
Der vollständige visuelle Vergleich zeigt alle 24 Quellen einschließlich der
fünf Platzhalter. Diese Stichprobe belegt keine allgemeine Formatabdeckung oder
Produktionsfehlerrate.

## Ergebnis

| Messung | Originale | JPEG-Vorschauen |
|---|---:|---:|
| Bilddateien der 19 unterstützten Quellen | 5.013.328 Bytes | 92.792 Bytes |
| HTTP-Bytes pro Lauf, einschließlich Header | 5.016.704 Bytes | 96.136 Bytes |
| Lokal: Median bis alle Bilder bereit | 155,7 ms | 30,0 ms |
| Lokal: kleinster–größter Lauf | 146,7–163,8 ms | 28,7–31,6 ms |
| Modell 4 Mbit/s, 40 ms: Median | 10.159,6 ms | 312,9 ms |
| Modell 4 Mbit/s, 40 ms: kleinster–größter Lauf | 10.152,1–10.162,8 ms | 310,5–325,7 ms |

Das sind **98,15 % weniger Bilddatei-Bytes** für den unterstützten Teilbestand.
Eine JPEG-Vorschau belegt durchschnittlich **4.884 Bytes**, also etwa 4,9 KB.
100.000 solche Dateien ergeben rund 488 MB reine Bilddaten; Quellenmetadaten und
Dateisystembelegung kommen hinzu. Der konfigurierte Cache bleibt zusätzlich
durch seine Byte-Obergrenze begrenzt.

Die lokale Renderer-Messung umfasst Decode, Größenänderung und JPEG-Encoding
bereits im Speicher vorhandener Originalbytes. Pro Quelle wurde ein erster
Durchlauf und anschließend der Median von fünf Wiederholungen erfasst. Der
Median dieser Wiederholungsmediane beträgt **26,6 ms pro Bild**. Der Median der
ersten Durchläufe beträgt 30,0 ms; diese sind keine unabhängigen JVM-Kaltstarts.
Externe Downloads, Datenbankabfragen, Cache-Schreiben und Produktionslast sind
darin nicht enthalten. Daraus folgt keine gemessene End-to-End-Zeit eines kalten
Produktionsabrufs und kein gemessener RAM-Verbrauch.

## Messaufbau und Sichtprüfung

- Pro Variante und Netzprofil fünf Wiederholungen, Reihenfolge paarweise
  abwechselnd; insgesamt 20 Ladezeitläufe.
- 36 Bild-Elemente mit 19 unterschiedlichen Quellen und identischer
  Wiederverwendung in beiden Varianten. Jeder Lauf erzeugte exakt 19 erfolgreiche
  Bildrequests.
- Originale und vorab erzeugte Vorschauen über denselben temporären lokalen
  HTTP-Server; frischer Chromium-Kontext, CDP-Cache deaktiviert und `no-store`.
- Zeitmessung vom Einfügen der Bilder bis zum erfolgreichen Decode aller 36
  Bilder plus zwei Animationsframes. Gemessen wird die vollständige Bildanzeige,
  nicht die Zeit bis zur Seiteninteraktivität oder zum ersten Bild.
- 4 Mbit/s entsprechen 500.000 Bytes/s. Das CDP-Modell hat 40 ms Latenz und
  beschreibt keine gemessene Mobilfunkverbindung.
- Sichtprüfung bei 76 × 44 CSS-Pixel Bildfläche und 3-Pixel-Rand, entsprechend
  82 × 50 CSS-Pixel Außenmaß, jeweils mit DPR 1 und 2. Die Vergleichsseite
  bildet die Marker-Bildfläche nach; Interaktionen werden separat durch die
  Frontend-Tests geprüft.

Beide Screenshots wurden geöffnet und visuell geprüft. Bei den 19 erfolgreichen
Vorschauen bleiben Motiv, zentrierter Ausschnitt und Erkennbarkeit in Markergröße
erhalten. Die JPEGs sind teilweise schärfer oder anders geglättet als das vom
Browser verkleinerte Original; verlustfreie Bildqualität wird nicht behauptet.
Die fünf Platzhalter sind sichtbar und ausdrücklich dokumentiert. Ein allgemeiner
FPS-Vorteil wurde nicht untersucht.

## Reproduktion und lokale Artefakte

Voraussetzungen sind ein kompiliertes Engine-Projekt, dessen Abhängigkeiten,
installierte Monitor-Dependencies und Chromium sowie der archivierte Originalbestand
unter `target/gem-thumbnail-probe/` mit `manifest.json` und `originals/`.
Der Bestand wird nicht neu aus dem Netz geladen und liegt außerhalb der
versionierten Quellen. Die Reproduktion auf einer neuen Maschine benötigt
diesen separat aufbewahrten Bestand.

```powershell
# Im Repository-Stamm, nachdem die Engine kompiliert wurde:
Push-Location engine
.\mvnw.cmd dependency:build-classpath '-Dmdep.outputFile=target/thumbnail-classpath.txt'
Pop-Location
$env:JAVA = 'C:/Program Files/Java/jdk-22/bin/java.exe'
# Optional: vorhandenen Chromium-Pfad verwenden, wenn Playwright ihn nicht selbst findet.
$env:CHROMIUM = "$env:LOCALAPPDATA/ms-playwright/chromium_headless_shell-1255/chrome-headless-shell-win64/chrome-headless-shell.exe"
node scripts/gem117-thumbnail-probe/measure.mjs
```

Optionale Argumente ersetzen Bestand und Ausgabeverzeichnis:
`node scripts/gem117-thumbnail-probe/measure.mjs <Bestand> <Ausgabe>`.
Der Java-Quellstarter nutzt die kompilierte Produktionsklasse und die generierte
Dependency-Classpath-Datei. Der lokale HTTP-Server bindet nur an `127.0.0.1`
und wird zusammen mit Chromium am Ende geschlossen.

Erzeugte Artefakte unter `target/gem117-thumbnail-probe/`:

- `render-results.json`: Ergebnis, Dateigrößen, Quelle, Abmessungen und
  Renderer-Zeiten pro Original, einschließlich aller Fallbacks.
- `summary.json` und `measurements.json`: Zusammenfassung und einzelne
  Browsermessungen.
- `thumbnails/`: tatsächlich erzeugte JPEGs.
- `comparison.html`, `comparison-dpr1.png`, `comparison-dpr2.png`: vollständiger
  visueller Vergleich einschließlich Fallbacks.

Quellen des Versuchs sind
`scripts/gem117-thumbnail-probe/ThumbnailProbe.java` und `measure.mjs`.
