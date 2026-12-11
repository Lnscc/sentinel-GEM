# Sentinel-GEM – Produktstand und Roadmap

Stand: 11. Dezember 2026

Sentinel-GEM zeigt, **was auf der Welt passiert, wo es passiert und welche
Berichte zum selben Ereignis gehören**. Das Lagebild, der News Explorer und die
Betriebsstatistik sind unter [sentinel-gem.com](https://sentinel-gem.com) verfügbar.
Diese Übersicht trennt ausgelieferte Funktionen von bewusst zurückgestellten
Produktideen. Linear bleibt die verbindliche Quelle für Anforderungen und Status.

## Ausgelieferter Produktstand

| Bereich | Verfügbares Verhalten | Nachweis |
|---|---|---|
| Grundlage | GDELT-Import, normalisierte Artikel, versionierte Story-Bildung und lesende REST API | [Artikelmodell](articles.md), [Stories](stories.md) |
| Lagebild und Filter | Verständliche Länderauswahl, Bedienung schmaler Desktop-Fenster und sichtbarer Kartenausschnitt als Filter; Suche, Zeitraum und URL bleiben nutzbar | [GEM-93](https://linear.app/sentinel-gem/issue/GEM-93), [GEM-97](https://linear.app/sentinel-gem/issue/GEM-97), [GEM-96](https://linear.app/sentinel-gem/issue/GEM-96) |
| Kartenbilder und Navigation | Stabile Cluster, Vorladen beim Ziehen und kleine, wiederverwendbare Vorschaubilder für Marker und Cluster | [GEM-116](https://linear.app/sentinel-gem/issue/GEM-116), [GEM-118](https://linear.app/sentinel-gem/issue/GEM-118), [GEM-117](https://linear.app/sentinel-gem/issue/GEM-117); [Bildcache und Grenzen](image-thumbnails.md) |
| News Explorer | Kartenunabhängige Suche über Stories und Artikel mit Filtern, Ergebnisnavigation, teilbarer URL und Zugriff auf Details und Originalquellen | [GEM-112](https://linear.app/sentinel-gem/issue/GEM-112) |
| Mobile Nutzung | Lagebild und Ereignisse untereinander, erreichbare Filter und Navigation zu Story-Details auf schmalen Bildschirmen | [GEM-133](https://linear.app/sentinel-gem/issue/GEM-133), im Epic [GEM-132](https://linear.app/sentinel-gem/issue/GEM-132) |
| Datenhaltung | Rollierender Bestand der letzten sieben Tage; ältere Artikel und zugehörige Daten werden bereinigt | [GEM-131](https://linear.app/sentinel-gem/issue/GEM-131); [Betrieb und Bereinigung](operations.md) |
| Betrieb und Statistik | Wiederanlauf und Bereinigung im Betrieb sowie Messwerte zu Speicherbelegung und Bereinigungszustand | [GEM-129](https://linear.app/sentinel-gem/issue/GEM-129), [GEM-134](https://linear.app/sentinel-gem/issue/GEM-134); [Statistik](statistics.md) |

Die priorisierte Liste im Lagebild bleibt auf höchstens 100 Treffer pro Abfrage
begrenzt; Kartenpositionen werden unabhängig davon aus dem gefilterten Bestand
geladen. Der Explorer bietet eine eigene Ergebnisnavigation. Die
Sieben-Tage-Aufbewahrung gilt auch für Recherche und Statistik; eine unbegrenzte
Artikel- oder Story-Historie ist kein Bestandteil des aktuellen Produkts.

Der Repository-Standard ist Clustering v1.3; dessen
[Freigabe und Aktivierung vom 17. November](analysis/GEM-87-release-decision.md)
sind dokumentiert. Der [VPS-Betriebsnachweis vom 11. Dezember](analysis/clustering-vps-status-2026-12-11.json)
zeigt einen abweichenden Stand: v1.1 ist `ACTIVE` und sichtbar, v1.3 ist `SHADOW`.
Dieser Nachweis belegt den beobachteten Zustand, nicht Zeitpunkt oder Grund der
Abweichung vom früheren Aktivierungsprotokoll. v1.4 bleibt ein nicht aktivierter
SHADOW-Kandidat. Eine ausgelieferte Oberfläche oder ein abgeschlossenes
Betriebs-Ticket ersetzt keine eigene Clustering-Freigabe.

## Roadmap-Einordnung

Das [Produktprojekt in Linear](https://linear.app/sentinel-gem/project/sentinel-gem-produktroadmap-9b0f6a8320b0)
bündelt die Entwicklungsrichtungen in GEM-107 bis GEM-111. Die Etappen sind keine
neue Umsetzungsreihenfolge und enthalten keine Termin- oder Lieferzusage.

| Etappe | Heutige Einordnung |
|---|---|
| Grundlage und Lagebild vervollständigen | Die vorgesehenen Kernfunktionen einschließlich Länderwahl, Kartenausschnitt und schmaler Desktop-Bedienung sind ausgeliefert; mobile Nutzung wurde zusätzlich umgesetzt. |
| Nutzung flüssiger machen – [GEM-108](https://linear.app/sentinel-gem/issue/GEM-108) | Stabile Cluster, Vorladen und Vorschaubilder sind vorhanden. Die gesonderten Optimierungen GEM-101, GEM-102 und GEM-104 bleiben Backlog. |
| Ereignisse vertiefen – [GEM-109](https://linear.app/sentinel-gem/issue/GEM-109) | Der Explorer ist ausgeliefert. Die Story-Timeline bleibt bewusst Backlog. Das Sammelissue steht weiterhin auf Todo. |
| Zusammenhänge erschließen – [GEM-110](https://linear.app/sentinel-gem/issue/GEM-110) | Topics und Themes bleiben Backlog. |
| Beobachtung unterstützen – [GEM-111](https://linear.app/sentinel-gem/issue/GEM-111) | Länderansichten, Watchlists und quellenbasierte Briefings bleiben zurückgestellte Entwicklungsrichtungen. |

## Nächste Arbeit

Aktuell ist kein konkretes weiteres Produktfeature zur unmittelbaren Umsetzung
eingeplant. Der Todo-Status von GEM-109 bezeichnet die Roadmap-Klammer und macht
die zurückgestellte Timeline nicht zu einem freigegebenen Umsetzungsticket.

Für die nächste geplante Funktion ist ein reguläres Ticket mit klarem Umfang und
prüfbaren Anforderungen auszuwählen oder anzulegen. Die folgenden Backlog-Themen
werden dadurch nicht aktiviert und sind keine Empfehlung für die nächste Arbeit.

## Bewusst zurückgestellt

| Thema | Erfasster Umfang und Einordnung |
|---|---|
| [GEM-101](https://linear.app/sentinel-gem/issue/GEM-101) | Kartenmarker bei Navigation inkrementell aktualisieren; Backlog. |
| [GEM-102](https://linear.app/sentinel-gem/issue/GEM-102) | Unveränderte Story-Aktualisierungen ohne vollständige Nutzlast beantworten; Backlog. |
| [GEM-104](https://linear.app/sentinel-gem/issue/GEM-104) | Suchskalierung mit PostgreSQL-Trigrammen und Volltextsuche bewerten; eine Untersuchung, keine beschlossene Umstellung; Backlog. |
| [Story-Timeline MVP / GEM-113](https://linear.app/sentinel-gem/issue/GEM-113) | Quellenchronik der Mitgliedsartikel in den Story-Details; Backlog. Publikationszeit, Erfassungszeit und Ereigniszeit bleiben getrennt. Story-/Versionswechsel und Aktualisierungsverhalten sind vor Umsetzung zu klären. Die aktuelle Aufbewahrung beträgt sieben Tage. Generierte Meilensteine sind nicht beschlossen. |
| [Topics MVP](https://linear.app/sentinel-gem/project/topics-mvp-dc5a242b3dae) und [Themes MVP](https://linear.app/sentinel-gem/project/themes-mvp-9d57ad737849) | Ereignisse in länger laufende Entwicklungen und fachliche Kategorien einordnen; Backlog. Der vorhandene Explorer benötigt diese Erweiterungen nicht. |

Weitere bewusst zurückgestellte Tickets bleiben unverändert Backlog:
[GEM-86](https://linear.app/sentinel-gem/issue/GEM-86) für inkrementelles
Zusammenführen bestehender Stories,
[GEM-90](https://linear.app/sentinel-gem/issue/GEM-90) für die Darstellung als
eigenständige Ereignisse,
[GEM-63](https://linear.app/sentinel-gem/issue/GEM-63) für syndication-bedingte
Story-Splits, [GEM-3](https://linear.app/sentinel-gem/issue/GEM-3) für Artikelsprache
und [GEM-5](https://linear.app/sentinel-gem/issue/GEM-5) für Artikelbeschreibungen.

Risikoscores, Krisenwarnungen, Medienbewertungen und ein KI-News-Chat bleiben
unentschiedene [Produktideen](global_news_engine_ideen.md), ohne Zusage oder
Einplanung. Längerfristige Quellenchroniken oder Briefings müssten mit der
beschlossenen Datenaufbewahrung vereinbar sein oder eine eigene Produktentscheidung
über zusätzliche Historie erhalten.

## Pflege

- Diese Übersicht bei ausgelieferten Funktionen oder bewusster Umpriorisierung abgleichen.
- Anforderungen, Priorität und Integrationsnachweise in Linear pflegen.
- Backlog-Themen erst nach ausdrücklicher Auswahl als nächste Arbeit einplanen.
- Aktuelle Betriebsverfahren und Grenzen in den verlinkten technischen Dokumenten pflegen.
