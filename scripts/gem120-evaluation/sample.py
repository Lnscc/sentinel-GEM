"""Preregistered deterministic blind-pair selection before partition outputs exist."""
import collections,datetime,hashlib,json,re
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]/'engine/target/gem120'
DATA=ROOT/'independent'
OUT=ROOT/'blind'
OUT.mkdir(exist_ok=True)
protocol={
 'createdAtUtc':datetime.datetime.now(datetime.timezone.utc).isoformat(),
 'seed':'GEM-120-blind-pairs-20261125-v1',
 'strata':{'gkgBoundary':60,'lexicalLookalikes':20,'strongTitle':20,'titleBoundaryNoGkg':20},
 'selection':'SHA256(seed:sorted article refs) within strata; no model partition results read',
 'lexicalLookalikes':'both titles >=6 distinct Unicode word tokens; Jaccard >=.45 and <1, title score >=.60; labels unconstrained',
 'labels':['SAME_STORY','DIFFERENT_STORY','UNCERTAIN'],
 'masking':'randomized pair order; labelers see only pair id, titles, domains, URLs and effective times; no similarity/context/stratum/cluster outputs',
 'decision':'Do not adopt the GKG score-uplift rule if new false merges are observed; no blanket production recommendation from enriched small set. Report gains, losses, unresolved cases and all changed-group effects.',
 'freeze':'labels and rationales hashed before any comparison run',
 'limits':'article-disjoint from snapshot8; temporal split does not prove event-disjointness; title-only labels when sufficient otherwise UNCERTAIN; no population estimates from enriched strata'}
protocol_file=OUT/'protocol.json'
if protocol_file.exists():
 protocol=json.loads(protocol_file.read_text(encoding='utf-8'))
else: protocol_file.write_text(json.dumps(protocol,indent=2)+'\n',encoding='utf-8')
if not (DATA/'replay'/'manifest.json').exists():
 print('Protocol frozen; waiting for candidate preparation')
 raise SystemExit(0)
assert not (DATA/'replay'/'baseline.json').exists(),'Partition outputs already exist; blind protocol invalid'
articles={r['articleRef']:r for r in map(json.loads,(DATA/'inputs.jsonl').read_text(encoding='utf-8').splitlines())}
pairs=list(map(json.loads,(DATA/'replay'/'candidate-pairs.jsonl').read_text(encoding='utf-8').splitlines()))
def key(p):return hashlib.sha256((protocol['seed']+':'+':'.join(sorted([p['a'],p['b']]))).encode()).hexdigest()
def lexical(p):
 a=set(re.findall(r'\w+',articles[p['a']]['normalizedTitle'].casefold()))
 b=set(re.findall(r'\w+',articles[p['b']]['normalizedTitle'].casefold()))
 return min(len(a),len(b))>=6 and .45<=len(a&b)/len(a|b)<1
strata={'gkgBoundary':[p for p in pairs if p['eligible']],
 'lexicalLookalikes':[p for p in pairs if lexical(p)],
 'strongTitle':[p for p in pairs if p['scoreMicros']>=800000],
 'titleBoundaryNoGkg':[p for p in pairs if p['scoreMicros']<700000 and not p['eligible']]}
selected=[];seen=set();selection=[]
for stratum,limit in protocol['strata'].items():
 count=0
 for p in sorted(strata[stratum],key=key):
  pair=tuple(sorted((p['a'],p['b'])))
  if pair in seen:continue
  seen.add(pair);selection.append(dict(p,stratum=stratum));count+=1
  if count>=limit:break
for i,p in enumerate(sorted(selection,key=lambda p:hashlib.sha256(('mask:'+key(p)).encode()).hexdigest()),1):
 def display(ref):
  a=articles[ref];return {k:a[k] for k in ['normalizedTitle','url','domain','effectiveAt']}
 selected.append({'id':f'P{i:03d}','left':display(p['a']),'right':display(p['b'])})
 p['id']=f'P{i:03d}'
(OUT/'selection-private.json').write_text(json.dumps(selection,indent=2)+'\n',encoding='utf-8')
for suffix,rows in [('all',selected),('a',selected[::2]),('b',selected[1::2])]:
 (OUT/f'pairs-{suffix}.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
counts=dict(collections.Counter(p['stratum'] for p in selection))
manifest={'createdAtUtc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'pairs':len(selected),'strata':counts,'poolSizes':{k:len(v) for k,v in strata.items()},'protocolSha256':hashlib.sha256(protocol_file.read_bytes()).hexdigest(),'blindPairsSha256':hashlib.sha256((OUT/'pairs-all.json').read_bytes()).hexdigest(),'beforePartitions':True}
(OUT/'selection-manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
print(json.dumps(manifest))
