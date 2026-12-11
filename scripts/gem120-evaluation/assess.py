"""Score frozen labels against final story membership and enumerate every changed block."""
from pathlib import Path
import collections,hashlib,itertools,json
ROOT=Path(__file__).resolve().parents[2]/'engine/target/gem120'
B=ROOT/'blind'; D=ROOT/'independent'; O=D/'replay'
freeze=json.loads((B/'labels-frozen.json').read_text(encoding='utf-8'))
for name,expected in freeze['files'].items():
 assert hashlib.sha256((B/name).read_bytes()).hexdigest()==expected, name+' changed after freeze'
labels={x['id']:x for x in json.loads((B/'labels-final.json').read_text(encoding='utf-8'))}
selected=json.loads((B/'selection-private.json').read_text(encoding='utf-8'))
assert len(labels)==len(selected)==len(set(labels))
excluded={x['id'] for x in json.loads((B/'exclusions.json').read_text())}
selected=[p for p in selected if p['id'] not in excluded]
articles={a['articleRef']:a for a in map(json.loads,(D/'inputs.jsonl').read_text(encoding='utf-8').splitlines())}
base=json.loads((O/'baseline.json').read_text());var=json.loads((O/'gkg.json').read_text())
def pairset(groups):return {tuple(sorted(p)) for g in groups for p in itertools.combinations(g['members'],2)}
basepairs=pairset(base);varpairs=pairset(var)
summary={};evaluated=[]
for stratum in ['all',*sorted(set(p['stratum'] for p in selected))]:
 rows=[p for p in selected if stratum=='all' or p['stratum']==stratum]
 b=collections.Counter();v=collections.Counter();d=collections.Counter()
 for p in rows:
  label=labels[p['id']]['label'];pair=tuple(sorted([p['a'],p['b']]))
  bp=pair in basepairs;vp=pair in varpairs
  if label=='UNCERTAIN':d['uncertain']+=1;continue
  assert label in ['SAME_STORY','DIFFERENT_STORY']
  positive=label=='SAME_STORY'
  def outcome(pred):return ('TP' if positive else 'FP') if pred else ('FN' if positive else 'TN')
  b[outcome(bp)]+=1;v[outcome(vp)]+=1
  if bp!=vp:d[('additionalTruePositive' if positive else 'newFalseMerge') if vp else ('newFalseSplit' if positive else 'fixedFalseMerge')]+=1
 def metrics(c):
  return dict(**{k:c[k] for k in ['TP','FP','FN','TN']},precision=c['TP']/(c['TP']+c['FP']) if c['TP']+c['FP'] else None,recall=c['TP']/(c['TP']+c['FN']) if c['TP']+c['FN'] else None)
 summary[stratum]={'pairs':len(rows),'baseline':metrics(b),'gkg':metrics(v),'changes':dict(d)}
for p in selected:
 pair=tuple(sorted([p['a'],p['b']]))
 evaluated.append(dict(p,label=labels[p['id']]['label'],rationale=labels[p['id']]['rationale'],baselineTogether=pair in basepairs,gkgTogether=pair in varpairs))
bs={frozenset(g['members']) for g in base};vs={frozenset(g['members']) for g in var}
affected=set().union(*(bs^vs)) if bs^vs else set()
parents={x:x for x in affected}
def root(x):
 while parents[x]!=x:parents[x]=parents[parents[x]];x=parents[x]
 return x
for g in base+var:
 members=[x for x in g['members'] if x in affected]
 for x in members[1:]:parents[root(x)]=root(members[0])
blocks=collections.defaultdict(list)
for ref in sorted(affected):blocks[root(ref)].append(ref)
blocks_out=[]
added=varpairs-basepairs;lost=basepairs-varpairs
for i,refs in enumerate(sorted(blocks.values()),1):
 pool=set(refs)
 def details(ref):return {k:articles[ref][k] for k in ['articleRef','normalizedTitle','url','domain','effectiveAt']}
 blocks_out.append({'id':f'C{i:03d}','articles':[details(r) for r in refs],
  'baselineGroups':[g for g in base if set(g['members'])<=pool],
  'gkgGroups':[g for g in var if set(g['members'])<=pool],
  'addedPairs':[list(p) for p in sorted(added) if p[0] in pool],
  'lostPairs':[list(p) for p in sorted(lost) if p[0] in pool]})
result={'blind':summary,'wholeComparison':{'articles':len(articles),'baselineGroups':len(base),'gkgGroups':len(var),'addedPairAssignments':len(added),'lostPairAssignments':len(lost),'affectedArticles':len(affected),'changedBlocks':len(blocks),'changedBaselineGroups':len(bs-vs),'changedGkgGroups':len(vs-bs)},'labelsFreeze':freeze}
review_files=[ROOT/f'group-review-{suffix}.json' for suffix in ['a','b']]
if all(path.exists() for path in review_files):
 reviews=[row for path in review_files for row in json.loads(path.read_text(encoding='utf-8-sig'))]
 expected={row['id']:row for row in blocks_out}
 assert len(reviews)==len(expected) and {row['id'] for row in reviews}==set(expected),'Incomplete or duplicate block review'
 counts={'added':collections.Counter(),'lost':collections.Counter()}
 for row in reviews:
  for kind,key in [('added','addedPairs'),('lost','lostPairs')]:
   actual=[tuple(sorted([pair['a'],pair['b']])) for pair in row[kind]]
   wanted={tuple(sorted(pair)) for pair in expected[row['id']][key]}
   assert len(actual)==len(set(actual)) and set(actual)==wanted,(row['id'],kind,'Incomplete pair review')
   for pair in row[kind]:
    assert pair['label'] in ['SAME_STORY','DIFFERENT_STORY','UNCERTAIN'] and pair['rationale']
    counts[kind][pair['label']]+=1
 result['postHocGroupReview']={'blocksReviewed':len(reviews),'added':dict(counts['added']),'lost':dict(counts['lost']),
  'additionalTruePositivePairs':counts['added']['SAME_STORY'],'newFalseMergePairs':counts['added']['DIFFERENT_STORY'],
  'fixedFalseMergePairs':counts['lost']['DIFFERENT_STORY'],'newFalseSplitPairs':counts['lost']['SAME_STORY'],
  'unresolvedAddedPairs':counts['added']['UNCERTAIN'],'unresolvedLostPairs':counts['lost']['UNCERTAIN'],
  'basis':'Post-hoc model review of titles/URLs; every changed pair and block, separate from pre-labeled blind evidence',
  'reviewSha256':{path.name:hashlib.sha256(path.read_bytes()).hexdigest() for path in review_files}}
(ROOT/'result.json').write_text(json.dumps(result,indent=2)+'\n',encoding='utf-8')
(ROOT/'blind'/'evaluated.json').write_text(json.dumps(evaluated,indent=2)+'\n',encoding='utf-8')
(ROOT/'changed-blocks.json').write_text(json.dumps(blocks_out,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
for suffix,rows in [('a',blocks_out[::2]),('b',blocks_out[1::2])]:
 (ROOT/f'changed-blocks-{suffix}.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print(json.dumps(result,indent=2))
