# Historical GEM-130 delta experiment

These scripts support the isolated storage experiment recorded on 5–6 December
2026. They are research tooling, not the application's production storage path.
The recorded measurements and `scriptSha256` values in
`docs/performance/delta-snapshot-storage-2026-12-05.json` describe the scripts used
at that time; they are not rewritten when a later safety fix changes a script.

The current `restore.py` additionally compares the requested dump's SHA-256 with
the staged archive before running `pg_restore`. A stale archive is rejected even
when its size matches. This guard requires Python 3.11 or newer. The historical
measurement does not claim to have exercised this later guard.

Run the network-free regression checks from the repository root:

```powershell
python -m unittest discover -s scripts/gem130-delta-benchmark -p test_restore.py -v
```
