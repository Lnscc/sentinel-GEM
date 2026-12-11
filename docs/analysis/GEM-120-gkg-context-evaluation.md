# GKG-Kontext für Story-Grenzfälle: Offline-Auswertung

Stand: 25. November 2026 · [GEM-120](https://linear.app/sentinel-gem/issue/GEM-120)

**Die getestete automatische GKG-Score-Anhebung wird nicht zur Übernahme empfohlen.** Sie findet zusätzliche zusammengehörige Artikel, verbindet aber auch klar getrennte Vorgänge und verschiebt bestehende Gruppen. Gemeinsame seltene Namen und ein genauer Ort belegen keine Ereignisidentität.

## Vergleich und vorab festgelegte Regel

Die unveränderte v1.3-Baseline wurde zunächst aus Snapshot 8 rekonstruiert: 4.620 verarbeitbare Artikel, 21.454 Titelkanten und exakt dieselben 2.893 Gruppen wie im Archiv. Die Sicherung enthält zusätzlich 14 nicht verarbeitbare Snapshot-Mitglieder. Saubere Quellen aus Commit `cfbebd60bc5a55d6555c6f3e21585fba711ff7b5` werden isoliert kompiliert; bestehende Arbeitsänderungen werden nicht verwendet.

Der neue Vergleich verwendet deterministisch 6.000 von 33.086 geeigneten späteren Artikeln aus Snapshot 79, Wasserstand 24. November 2026, 07:22:05 UTC. Ihre effektiven Zeitpunkte liegen zwischen 23. November 20:41 und 24. November 07:00 UTC. Keine Artikelreferenz kommt in Snapshot 8 vor. Die Auswahl erfolgt nach `md5('GEM-120-independent-20261125:' || article_ref)`; beide Varianten sehen exakt dieselben Inputs und dieselben unveränderten 1.536-dimensionalen Embeddings. Auf diesem eingefrorenen Teilbestand wird v1.3 erneut berechnet; die historische v1.1-Zuordnung von Snapshot 79 ist keine Vergleichsvariante.

GKG hebt einen Paarwert ausschließlich von `[0,600000; 0,700000)` auf `0,700000`, wenn:

- die Artikel höchstens 24 Stunden auseinanderliegen;
- sie mindestens zwei gemeinsame, typisierte Personen-/Organisationsnamen besitzen, die jeweils in 2 bis 10 Artikeln dieses eingefrorenen Pools vorkommen;
- mindestens eine gemeinsame Orts-ID unterhalb der Länderebene vorliegt.

Namen werden mit NFKC, Kleinschreibung und vereinheitlichten Leerzeichen normalisiert. Orts-IDs enthalten Land, Typ und Feature-ID. Es zählen nur GKG-Records mit Quell-, Eingangs- und Parsingzeit bis zum Snapshot-Wasserstand. Titel-Subjektprüfung, vollständige Verknüpfungsprüfung, Medoid-Auswahl und übrige v1.3-Partitionierung bleiben erhalten; nur der qualifizierte Paarwert ändert sich.

Die Seltenheitsschwelle 2 bis 10 wurde vor der Auswertung festgelegt. Dies ist eine neue, vollständig spezifizierte Variante; die frühere undokumentierte Seltenheitsgrenze und deren 50 neue/fünf entfallene Zuordnungen werden damit nicht exakt repliziert. Auf Snapshot 8 liefert die neue Regel 16 neue und keine entfallenen Paarzuordnungen; diese Altfälle sind kein unabhängiger Nutzennachweis.

## Blindbewertung vor dem Gruppenvergleich

Vor der Berechnung der neuen Partitionen wurden 120 Paare deterministisch gezogen: 60 GKG-Grenzfälle, 20 lexikalisch ähnliche Titelpaare, 20 starke Titelpaare und 20 Grenzfälle ohne qualifizierendes GKG-Signal. Zwei isolierte Modell-Annotatoren erhielten nur Titel, URL, Domain und Zeitpunkt. Eine Konsistenzprüfung fand ebenfalls verdeckt vor den Modellentscheidungen statt. Es gab keine angestrebte Klassenverteilung und keine Anpassung der GKG-Regel an die Labels.

Im gesamten 6.000er-Pool überlappen 127 verschiedene Titelhashes mit Snapshot 8; sie betreffen 563 Artikel. Deshalb wurden vor Öffnung der Partitionen 24 Stichprobenpaare mit bereits bekannten Titelhashes ausgeschlossen. Es verbleiben 96 artikel- und titelgetrennte Paare: 62 `SAME_STORY`, neun `DIFFERENT_STORY` und 25 `UNCERTAIN`. Die Labels und Ausschlüsse wurden am 25. November um 14:54:29 UTC mit SHA-256 versiegelt. Die erste neue Baseline-Ausgabe entstand danach um 14:55:52 UTC.

Die Labels beruhen auf den gespeicherten Titeln und URL-Slugs, nicht auf abgerufenen Volltexten oder einem menschlich adjudizierten Goldstandard. Unsichere Fälle werden separat geführt. Die zeitliche Trennung beweist keine vollständige Ereignisdisjunktheit.

## Ergebnis des vorab gelabelten Satzes

Alle Werte betreffen die **endgültige gemeinsame Gruppenzugehörigkeit**, einschließlich indirekter Wirkungen. Die 25 unsicheren Paare sind aus TP/FP/FN/TN ausgeschlossen.

| Kennzahl auf 71 eindeutig gelabelten Paaren | Titel-Baseline v1.3 | GKG-Zusatzregel |
| --- | ---: | ---: |
| Zusammengehörige Paare richtig verbunden (TP) | 22 | 41 |
| Getrennte Ereignisse fälschlich verbunden (FP) | 1 | 4 |
| Zusammengehörige Paare fälschlich getrennt (FN) | 40 | 21 |
| Getrennte Ereignisse richtig getrennt (TN) | 8 | 5 |
| Präzision innerhalb dieser Stichprobe | 95,7 % | 91,1 % |
| Recall innerhalb dieser Stichprobe | 35,5 % | 66,1 % |

Damit entstehen **19 zusätzliche echte Treffer und drei neue Fehlzusammenführungen**. Im Blindtest entstehen keine neuen falschen Trennungen und keine korrigierten Fehlzusammenführungen. Die Zahlen zählen Artikelpaare, nicht unterschiedliche Ereignisse. Das angereicherte Sampling erlaubt keine Aussage über Produktionspräzision oder Produktionsrecall.

Die drei neuen Blindtest-Fehler sind fachlich konkret:

- `P026`: INEC gewinnt Unterstützung für Wahlen; INEC befragt 54 Beschäftigte zu Registrierungsverstößen. Zwei getrennte Handlungen derselben Behörde.
- `P081`: Pomerantz-Mitteilung zu NVIDIA und Pomerantz-Mitteilung zu O-I Glass. Verschiedene beklagte Unternehmen und Verfahren.
- `P107`: Kamal Piyada gegen United India Insurance vom 19. November und National Insurance gegen Mamta Devi vom 23. November. Verschiedene Rechtsfälle.

Zusätzliche Treffer betreffen etwa die Meldungen zum in Philadelphia gefundenen vermissten Mann aus Maryland, zum Flughafen-Vorfall um Saurav Das und zur Ansprache Tinubus an Igbo-Unterstützer in Lagos.

## Vollständige Prüfung veränderter Gruppen

Der gesamte Vergleich ergibt 3.852 Baseline-Gruppen und 3.819 GKG-Gruppen. Betroffen sind 97 Artikel in 33 verbundenen Änderungsbereichen: 68 alte Gruppen werden zu 35 neuen Gruppen. Es entstehen 78 neue Paarzuordnungen; drei frühere Paarzuordnungen entfallen.

Alle 33 Bereiche und alle 81 geänderten Paarzuordnungen wurden anschließend anhand der Titel/URLs geprüft. Diese **nachträgliche Gruppenprüfung ist getrennt vom Blindtest** und zählt dessen Fälle teilweise erneut; beide Tabellen dürfen nicht addiert werden.

| Änderung | Nachträgliche fachliche Bewertung |
| --- | ---: |
| Zusätzliche zusammengehörige Paare | 65 |
| Neue Fehlzusammenführungen | 6 |
| Noch unklare neue Paarzuordnungen | 7 |
| Korrigierte Fehlzusammenführungen durch entfallene Zuordnung | 2 |
| Neue falsche Trennung durch entfallene Zuordnung | 1 |

Unter den weiteren Fehlverbindungen befinden sich getrennte Parteitreffen im selben Wahlkontext, unterschiedliche wirtschaftliche Entwicklungen desselben Films und ein Spielbericht gegenüber einer Spieler-/Aufstellungsanalyse. Die neue falsche Trennung betrifft die DNC-Ankündigung von zwölf Debatten samt Dark-Money-Regel gegenüber dem Bericht über genau diese Regel. Zwei entfallene Zuordnungen trennen dagegen einen Bericht zur Astronautenausbildung von der konkreten Crew-Ankündigung. Das zusätzliche Signal verändert also auch bestehende Zuordnungen; bloßes Zählen neuer GKG-Kanten würde diese Wirkung übersehen.

## Entscheidung und Grenzen

Die untersuchte Score-Anhebung wird verworfen. Weitere GKG-Untersuchungen sind nur sinnvoll, wenn getrennte Akteure, Handlungen, Verfahren und Anlässe zuerst als Gegenbelege behandelt werden und eine neue, vor der Auswertung gelabelte Stichprobe mit belastbareren Inhaltsbelegen einen Vorteil zeigt. GKG kann Kandidaten oder Kontext liefern; die hier getestete Koinzidenzregel reicht nicht als zusätzliche positive Identitätsentscheidung.

Neun bestätigte Negativpaare sind ein kleiner Sicherheitsnachweis, 25 von 96 Paaren bleiben unsicher und die Gruppenprüfung verwendet ebenfalls Metadaten. Diese Grenzen schränken die Größe des belegten Nutzens ein. Die beobachteten konkreten Fehlzusammenführungen reichen dennoch aus, die getestete automatische Anhebung nicht zu empfehlen. Es wurde keine Produktionsregel implementiert und nichts auf dem VPS geändert.

Alle 6.000 Artikel besitzen GKG. Neutralität fehlender Daten ist daher durch synthetische Fälle und die vollständige Ablation nachgewiesen: Ohne Overrides stimmt die experimentelle Partition exakt mit der Baseline überein. Das bedeutet kein Versprechen unveränderter Mitgliedschaft jedes kontextlosen Artikels, wenn andere Artikel durch Zusatzkanten umgruppiert werden. Die Partition ist bei umgekehrter Eingabereihenfolge identisch.

## Artefakte und Prüfung

- [Maschinenlesbare Ergebnisse und Provenienz](GEM-120-gkg-context-results.json)
- [Alle Blindpaare, Ausschlüsse und 33 Gruppenbewertungen](GEM-120-gkg-context-corpus.json)
- [Reproduzierbarer Ablauf](../../scripts/gem120-evaluation/README.md)

Build, neun synthetische Gate-Prüfungen, Baseline-/Uplift-/Neutralitäts-Selbsttest, exakter Archivabgleich, leere Kontext-Ablation, Reihenfolgeprüfung, vollständige Paarabdeckung, Label-Hashprüfung, Python-Syntaxprüfung und `git diff --check` sind bestanden. Die Untersuchungsdateien liegen lokal und sind noch nicht committed oder in die gemeinsame Default-Branch-Historie integriert.
