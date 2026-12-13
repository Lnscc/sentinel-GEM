# GEM-139: Kartenmodul vorladen, erste Story priorisieren

Lokaler Nachweis vom 13. Dezember 2026 auf Basis von main `7c8e577`.
Das Zwei-Sekunden-Ziel ist damit noch nicht abgenommen.

## Beobachtung und gewählte Änderung

Vier normale Produktionsnavigationen auf Release `532b06c` zeigten den Start
des Kartenmoduls erst 42–61 ms nach Story-DOM. Desktop-Storys kalt/warm:
2,278/1,655 s; erste Kartenbilder 3,672/3,174 s. Mobil-DOM liegt unterhalb des
initialen Viewports; Kartenbilder dort 2,924/1,757 s. Keine künstliche Drosselung.
Diese Stichprobe belegt keinen Bevölkerungs-p95 oder isolierten Codeeffekt.

Die Listenanfrage beginnt weiterhin zuerst. Während der Browser Leerlauf hat,
lädt ein abbrechbarer Fetch mit niedriger Priorität das Karten-JavaScript vor.
**Sobald Listenheader eintreffen, endet die Spekulation vor dem Lesen des Bodys.**
Ein fertig geladener Vorabruf kann den normalen HTTP-Cache wärmen; ein abgebrochener
Teilabruf ist kein nachgewiesener Cachegewinn. Modulimport, Kartendaten und
Karteninitialisierung bleiben hinter der ersten Liste beziehungsweise ihrem
Fehlerzustand. Die bestehenden Lazy-/Fehlerpfade bleiben nutzbar.

Vite schreibt die tatsächliche versionierte Chunk-URL als Metadatum ins HTML;
der Client enthält keinen festen Produktionsdateinamen. Es wird kein Inline-
Skript hinzugefügt. Datensparmodus und initial direkt geöffnete Story-Details
überspringen den Vorabruf. Beim Unmount werden geplante Aufgaben und der eigene
Fetch abgebrochen. Verspätete Header bereits abgebrochener Listenanfragen dürfen
keine aktuelle Spekulation beenden.

Keine neue Abhängigkeit, Migration, API-JSON-/Statusänderung, Datenbankabfrage
oder Änderung von Filter-/Retentionregeln. Server-/Cacheheader unverändert.

## Warum frühes Importieren allein verworfen wurde

Kontrolliertes localhost-HTTP mit Produktionsbundles, gzip Stufe 4, identischen
100 Storys und 1.200 ms Serverwartezeit. Zwei Profile, jeweils vier kalte
Navigationen in Reihenfolge Baseline/Kandidat/Kandidat/Baseline:

| Versuch bei 1 Mbit/s / 100 ms | Erste Story, Baseline | Kandidat | Ergebnis |
| --- | --- | --- | --- |
| Früher dynamischer Import | 3,513/3,442 s | 3,921/3,912 s | Median etwa 439 ms später; verworfen |
| modulepreload mit Low-Hinweis | 3,430/3,440 s | 3,909/3,944 s | Median etwa 491 ms später; verworfen |
| Abbrechbarer Fetch bis Listenheader | 3,438/3,429 s | 3,444/3,443 s | Etwa 10 ms Unterschied, keine entsprechend große Regression |

Im zweiten Versuch war die Priorität nachweislich Low; der Hinweis allein
verhinderte unter HTTP/1.1 die Konkurrenz beim Storybody nicht. Die TTFB blieb
gleich. Im dritten Versuch endet der langsame Vorabruf an der Header-Grenze;
der reguläre Modulimport folgt erst nach der sichtbaren Story. Etwa 133 kB
komprimierte Zusatzarbeit pro langsamem Fall wurden gemessen. In diesem Fall
wird das Modul nicht früher fertig; der Story-Vorrang wird erhalten.

Das normale Profil des dritten Versuchs zeigte 1,363/1,319 s Baseline gegenüber
1,333/1,323 s Kandidat. Der abgeschlossene Vorabruf wurde beim späteren Import
aus dem Diskcache genutzt, null zusätzliche Netzbytes und etwa 3–4 ms. Dies ist
ein kontrollierter Nachweis, kein universelles Cache-/Browserversprechen.

Die finale Cache-Simulation nutzt für beide Varianten dieselbe etwa fünf Minuten
alte Last-Modified-Zeit, ETag und bedingtes 304, ohne explizites statisches
Cache-Control; API bleibt no-store. Externe Bilder und Stil sind Fixtures,
Positionen leer. Kein Bild-/Basiskartenbenchmark. HTTP-Cache war aktiv; dafür
wurde die den Cache deaktivierende Playwright-Routingfunktion nicht verwendet.
Die beiden früheren Serien hatten stärkere Cacheheader und sind separat
archiviert; ihre jeweiligen Varianten wurden innerhalb der Serie gleich behandelt.

## Verifikation und Grenzen

92 Unit-Tests, Produktionsbuild und vollständige 37 Browserfälle grün. Neue
Prüfungen decken Idle- und Timerpfad, Abbruch beim Listenergebnis, nutzbare Liste
bei blockiertem/fehlendem Modul, Header vor ausstehendem JSON, verspätete alte
Header sowie unterlassenen Vorabruf bei Datensparen oder Detailstart ab.
Ein lokaler Reviewbefund zum Detailstart wurde mit Guard und Regressionstest
behoben. Die Messung des finalen Verfahrens erfolgte vor diesem zusätzlichen
konservativen Guard; dessen Normalpfad ist unverändert. Aktuelle unabhängige
Cloud-Prüfung, CI und Produktionsnachmessung folgen im normalen Releaseablauf.

Rohbelege lokal: `target/map-preload-perf/{report.md,result.json}` sowie die
getrennt erhaltenen High-/Low-Prototypen. Live-Baseline und passiver CDP-Probe:
`target/gem139-followup-2026-12-13/browser-pre-map-preload-*`.
Netzwerkprioritäten sind Hinweise; vgl. [MDN zu Prioritätshinweisen](https://developer.mozilla.org/en-US/docs/Web/API/HTMLLinkElement/fetchPriority).
