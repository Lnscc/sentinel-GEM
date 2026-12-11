"""Small executable checks of the frozen context gate, without inspecting article data."""
from pathlib import Path
import base64,hashlib,json,math,struct,subprocess
ROOT=next(parent for parent in Path(__file__).resolve().parents if (parent/'engine/pom.xml').is_file())
HERE=ROOT/'engine/target/gem120/replay'
CP=(HERE/'classpath.txt').read_text()
MAIN='com.example.globalnewsenginev1.stories.snapshot.Gem120Replay'
OUT=HERE/'selfcheck'
OUT.mkdir(exist_ok=True)
RULES={'snapshotId':8,'snapshotKey':'fixture','snapshotInputHash':'fixture','versionKey':'v1.3','dimension':2,'windowHours':24,'threshold':'0.700000','searchMode':'exact-cosine-radius-v1','componentRuleVersion':'complete-linkage-template-coherent-v2'}
(OUT/'rules.json').write_text(json.dumps(RULES))
def article(ref,cosine,context=True,time='2026-01-01T00:00:00Z'):
    vector=struct.pack('>ff',cosine,math.sqrt(1-cosine*cosine))
    return {'articleInputId':1,'articleRef':ref,'articleInputFingerprint':'fixture','effectiveAt':time,'effectiveAtSource':'publishedAt','normalizedTitle':'Report about a specific event','titleInputHash':'fixture','embeddingArtifactId':1,'vectorHash':hashlib.sha256(vector).hexdigest(),'vectorBytesBase64':base64.b64encode(vector).decode(),'embeddingDimension':2,'people':['Alice Smith'] if context else [],'organizations':['Specific Police Agency'] if context else [],'locations':['US:TX:fixture'] if context else []}
def run_case(name,rows,expected):
    directory=OUT/name
    directory.mkdir(exist_ok=True)
    source=directory/'inputs.jsonl'
    source.write_text(''.join(json.dumps(row)+'\n' for row in rows))
    completed=subprocess.run(['java','-Xmx256m','-cp',CP,MAIN,'prepare',str(source),str(OUT/'rules.json'),str(directory)],capture_output=True,text=True,check=True,timeout=30)
    actual=json.loads(completed.stdout)['qualifyingBoostPairs']
    assert actual==expected,(name,actual,expected)
run_case('qualifies',[article('a',1),article('b',.65)],1)
run_case('lower-bound-inclusive',[article('a',1),article('b',.60)],1)
run_case('upper-bound-exclusive',[article('a',1),article('b',.70)],0)
run_case('missing-context',[article('a',1),article('b',.65,False)],0)
run_case('time-window-inclusive',[article('a',1),article('b',.65,time='2026-01-02T00:00:00Z')],1)
run_case('outside-window',[article('a',1),article('b',.65,time='2026-01-02T00:00:00.000001Z')],0)
rows=[article('a',1),article('b',.65)]
rows[1]['organizations']=[]
run_case('one-shared-entity-insufficient',rows,0)
rows=[article('a',1),article('b',.65)]
rows[1]['locations']=[]
run_case('missing-specific-location',rows,0)
run_case('non-rare-entities',[article(str(i),1 if i==0 else .65) for i in range(11)],0)
subprocess.run(['java','-Xmx256m','-cp',CP,MAIN,'selftest'],check=True,timeout=30)
print('9 context-gate cases plus baseline/uplift/neutrality selftest passed')
