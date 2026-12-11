# Offline GKG comparison

This harness never opens a database or publishes a story. It compiles the clean partition,
cosine, and title-subject code from a recorded git revision into `engine/target/gem120/replay`.
The experimental class only overrides qualifying pair scores; the complete-linkage title veto
and partition algorithm remain unchanged. Existing working-tree source edits are not copied.

Prerequisites: Python 3, Java 21+, and the compiled engine. From `engine/`, create a dependency
classpath with `./mvnw.cmd -q dependency:build-classpath -Dmdep.outputFile=target/runtime-classpath.txt`.
Then, from repository root (PowerShell):

```powershell
python scripts/gem120-evaluation/replay/build.py cfbebd60bc5a55d6555c6f3e21585fba711ff7b5
python scripts/gem120-evaluation/replay/check.py
$cp = Get-Content engine/target/gem120/replay/classpath.txt -Raw
java -Xmx1536m -cp $cp com.example.globalnewsenginev1.stories.snapshot.Gem120Replay prepare INPUTS.jsonl RULES.json OUTPUT
# Freeze blinded labels before comparing final groups.
java -Xmx1536m -cp $cp com.example.globalnewsenginev1.stories.snapshot.Gem120Replay compare INPUTS.jsonl RULES.json OUTPUT
```

`prepare` exports scored title candidates without calculating either partition. `baseline`
calculates only unchanged title groups. `compare` exports both final partitions and checks
empty-context equality and determinism with reversed input order.

Each JSONL input has `articleInputId`, `articleRef`, `articleInputFingerprint`, `effectiveAt`
(UTC ISO-8601), `effectiveAtSource`, `normalizedTitle`, `titleInputHash`, `embeddingArtifactId`,
`vectorHash`, `vectorBytesBase64` (or `vectorBytesHex`), `embeddingDimension`, and arrays
`people`, `organizations`, `locations`. Location strings must already be canonical IDs below
country granularity. Context must be restricted to records available at the frozen watermark.
Rules are the fields of `StoryPartitionService.SnapshotRules` in a JSON object.

The preregistered gate requires at least two shared typed person/organization names with
article frequency 2..10 in the frozen input pool and one shared subcountry location ID.
Names are NFKC-normalized, lowercased, trimmed, and whitespace-collapsed. Within the inclusive
24-hour window, six-decimal HALF_UP cosine scores in `[0.600000, 0.700000)` are raised to
`0.700000`. Missing context produces no override. Group changes may indirectly involve
articles without context; absence is never negative evidence. This is a newly specified gate,
not an exact reconstruction of the earlier experiment's undocumented rarity threshold.

All generated article, vector, candidate and group files belong under ignored `engine/target/`.
The build records baseline/experimental source hashes; the replay records input/rule/output
hashes and counts. The checks use synthetic fixtures and never expose real article decisions.

The frozen corpus `docs/analysis/GEM-120-gkg-context-corpus.json` and
`Gem120Replay.java` retain their original CRLF bytes through `.gitattributes`.
Their recorded SHA-256 values cover those exact bytes on every checkout; do not
normalize their line endings when verifying the historical evidence.

The Snapshot-8 reproduction matched all 4,620 archived articles in all 2,893 final groups
exactly (unordered membership sets), and reproduced the 21,454 baseline title edges.
This validates the title baseline; the newly declared rarity gate is not a reproduction of
the previous experiment's final pair deltas.
