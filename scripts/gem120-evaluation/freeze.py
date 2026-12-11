"""Seal blind judgments and seen-title exclusions before opening partition results."""
import collections,datetime,hashlib,json
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]/'engine/target/gem120'
B=ROOT/'blind'
seal=B/'labels-frozen.json'
if seal.exists():
    existing=json.loads(seal.read_text(encoding='utf-8'))
    for name,digest in existing['files'].items():
        assert hashlib.sha256((B/name).read_bytes()).hexdigest()==digest,name+' changed after freeze'
    print('Existing label freeze verified:',existing['frozenAtUtc'])
    raise SystemExit(0)
assert not (ROOT/'independent/replay/baseline.json').exists(),'Partition outputs precede labels'
assert not (ROOT/'independent/replay/gkg.json').exists(),'Partition outputs precede labels'
labels={}
for suffix in ['a','b']:
    expected={p['id'] for p in json.loads((B/f'pairs-{suffix}.json').read_text(encoding='utf-8'))}
    raw=json.loads((B/f'labels-{suffix}.json').read_text(encoding='utf-8-sig'))
    assert len(raw)==len(expected) and {x['id'] for x in raw}==expected
    labels.update({x['id']:x for x in raw})
    review=B/f'labels-{suffix}-review.json'
    if review.exists():
        for row in json.loads(review.read_text(encoding='utf-8-sig')):
            assert row['id'] in expected
            labels[row['id']]=row
for row in labels.values():
    assert row['label'] in ['SAME_STORY','DIFFERENT_STORY','UNCERTAIN'] and row['rationale']
old={a['titleInputHash'] for a in map(json.loads,(ROOT/'snapshot8/inputs.jsonl').read_text(encoding='utf-8').splitlines())}
articles={a['articleRef']:a for a in map(json.loads,(ROOT/'independent/inputs.jsonl').read_text(encoding='utf-8').splitlines())}
selected=json.loads((B/'selection-private.json').read_text(encoding='utf-8'))
assert len(labels)==len(selected) and set(labels)=={p['id'] for p in selected}
exclusions=[{'id':p['id'],'reason':'At least one normalized title hash already occurred in snapshot8'} for p in selected if any(articles[p[k]]['titleInputHash'] in old for k in ['a','b'])]
(B/'exclusions.json').write_text(json.dumps(exclusions,indent=2)+'\n',encoding='utf-8')
(B/'labels-final.json').write_text(json.dumps(sorted(labels.values(),key=lambda x:x['id']),ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
files=['protocol.json','pairs-all.json','selection-private.json','selection-manifest.json','exclusions.json','labels-a.json','labels-b.json','labels-final.json']
files += [f'labels-{s}-review.json' for s in ['a','b'] if (B/f'labels-{s}-review.json').exists()]
excluded={p['id'] for p in exclusions}
manifest={'frozenAtUtc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'beforeIndependentPartitionOutputs':True,'files':{f:hashlib.sha256((B/f).read_bytes()).hexdigest() for f in files},'rawPairs':len(labels),'excludedSeenTitlePairs':len(excluded),'eligiblePairs':len(labels)-len(excluded),'eligibleLabels':dict(collections.Counter(x['label'] for x in labels.values() if x['id'] not in excluded)),'annotationBasis':'Two isolated model annotators, titles and URL slugs only, with blind consistency review before partition comparison; uncertain excluded from confirmed metrics.'}
seal.write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
print(json.dumps(manifest,indent=2))
