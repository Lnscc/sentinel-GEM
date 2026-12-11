# GEM-120: reproduzierbarer Offline-Vergleich

Die [Auswertung](../../docs/analysis/GEM-120-gkg-context-evaluation.md) und die beiden JSON-Artefakte daneben enthalten den abgeschlossenen Versuch. Die getestete GKG-Score-Anhebung wird nicht zur Übernahme empfohlen. Die Werkzeuge verändern keine Produktionsregel.

## Datenbasis

Verwendet wird die bereits lokal wiederhergestellte PostgreSQL-Sicherung unter `engine/target/gem122-local-benchmark/source.dump`, SHA-256 `73c738ae40a0136b55b4383a46a31c0b0c94cdece3efff0d60288babb302001b`. Die Restore-Auswahl `engine/target/gem122-local-benchmark/restore-selected.list` lässt Rohpayloads und Paarentscheidungshistorie aus; kanonische GKG-Daten, Inputs, Embeddings, Snapshot-Mitglieder und archivierte Story-Mitgliedschaften sind vorhanden. Hinweise zur vorhandenen lokalen Kopie: [lokaler Vergleich](../../docs/performance/story-incremental-local-2026-11-24.md).

`export.py` erwartet ausschließlich den lokalen Docker-Desktop-Kontext `desktop-linux`, Container `gem122-local-postgres`, Datenbank `gem122_seed`. Es prüft den lokalen Named-Pipe-Endpunkt und führt SQL in `READ ONLY` aus. Docker und die lokale Kopie müssen laufen; die Sicherung wird nicht in Produktion wiederhergestellt. Exportierte Artikel-, Kontext- und Vektordaten bleiben im ignorierten `engine/target/gem120/`.

## Ablauf auf einer frischen Versuchskopie

Python 3, Java 21+ und kompilierte Engine-Klassen werden benötigt. Die [Replay-Anleitung](replay/README.md) beschreibt den Maven-Dependency-Classpath. Keine neuen Bibliotheken erforderlich.

```powershell
python scripts/gem120-evaluation/export.py
python scripts/gem120-evaluation/replay/build.py cfbebd60bc5a55d6555c6f3e21585fba711ff7b5
python scripts/gem120-evaluation/replay/check.py
$cp = Get-Content engine/target/gem120/replay/classpath.txt -Raw
java -Xmx1536m -cp $cp com.example.globalnewsenginev1.stories.snapshot.Gem120Replay prepare engine/target/gem120/independent/inputs.jsonl engine/target/gem120/independent/rules.json engine/target/gem120/independent/replay
python scripts/gem120-evaluation/sample.py
```

Danach `blind/pairs-a.json` und `blind/pairs-b.json` getrennt annotieren. Annotatoren dürfen weder Scores, GKG-Kontext, Strata noch Partitionsentscheidungen sehen. Erwartet werden `blind/labels-a.json` und `blind/labels-b.json`: Listen mit `id`, `label` (`SAME_STORY`, `DIFFERENT_STORY`, `UNCERTAIN`), `rationale`, `confidence`, `evidenceBasis` und `verifiedSources`. Eine verdeckte Konsistenzprüfung darf zusätzliche `labels-a-review.json`/`labels-b-review.json` mit korrigierten Einzelurteilen erzeugen, bevor die Labels endgültig eingefroren werden. `freeze.py` berechnet die Ausschlüsse bereits bekannter Titelhashes, führt die Urteile zusammen und versiegelt alle Dateien. Wenn bereits ein Seal existiert, prüft es die Hashes und verändert nichts.

```powershell
python scripts/gem120-evaluation/freeze.py
java -Xmx1536m -cp $cp com.example.globalnewsenginev1.stories.snapshot.Gem120Replay compare engine/target/gem120/independent/inputs.jsonl engine/target/gem120/independent/rules.json engine/target/gem120/independent/replay
python scripts/gem120-evaluation/assess.py
```

`assess.py` prüft die eingefrorenen Hashes, bewertet finale Gruppenzugehörigkeit und erzeugt `changed-blocks-a.json`/`changed-blocks-b.json`. Diese nachträglich offen gezeigten Bereiche separat beurteilen; Blindlabels bleiben unverändert. `group-review-a.json`/`group-review-b.json` enthalten je Block `id`, `added`, `lost`, `summary`. Jedes geänderte Paar muss in `added` oder `lost` genau einmal mit `a`, `b`, `label`, `rationale` vorkommen. Ein erneuter Aufruf von `assess.py` validiert die vollständige Abdeckung und ergänzt die getrennte Gruppenbewertung.

Die Originalreproduktion erfolgt mit denselben Replay-Befehlen auf `snapshot8/inputs.jsonl`/`rules.json`. Die Baseline-Mitgliedsmengen werden mit `snapshot8/archived-memberships.json` verglichen, unabhängig von Story-ID oder Medoid. Im abgeschlossenen Versuch waren alle 2.893 Gruppen exakt identisch. Das endgültige JSON-Korpus archiviert die untersuchten Paar- und Gruppenevidenzen ohne Embedding-Vektoren oder Zugangsdaten.

Der gesamte Ablauf arbeitet offline nach dem Export und öffnet keine Artikelquellen. Die Titel-/URL-Labels sind deshalb als begrenztes Screening ausgewiesen. Ein bereits ausgewerteter Satz darf nicht durch Anpassung der Regel wieder als unabhängiger Nachweis verwendet werden.
