"""Build the offline replay from a recorded clean git revision; production sources stay untouched."""
from pathlib import Path
import hashlib,json,os,re,shutil,subprocess,sys
HERE=Path(__file__).resolve().parent
ROOT=next(parent for parent in HERE.parents if (parent/'engine/pom.xml').is_file())
WORK=ROOT/'engine/target/gem120/replay'
SRC=WORK/'src/com/example/globalnewsenginev1/stories/snapshot'
SRC.mkdir(parents=True,exist_ok=True)
revision=sys.argv[1] if len(sys.argv)>1 else 'HEAD'
source_commit=subprocess.check_output(['git','rev-parse',revision+'^{commit}'],cwd=ROOT,text=True).strip()
path='engine/src/main/java/com/example/globalnewsenginev1/stories/snapshot/StoryPartitionService.java'
source=subprocess.check_output(['git','show',source_commit+':'+path],cwd=ROOT).decode()
(SRC/'StoryPartitionService.java').write_text(source,encoding='utf-8')
experimental=source.replace('StoryPartitionService','GkgPartitionService')
experimental=re.sub(r'    public record SnapshotRules\(.*?\) \{ \}\n','',experimental,flags=re.S)
experimental=re.sub(r'\bSnapshotRules\b','StoryPartitionService.SnapshotRules',experimental)
anchor='public class GkgPartitionService {'
assert experimental.count(anchor)==1
experimental=experimental.replace(anchor,anchor+'\n    static java.util.Map<Long, Long> scoreOverrides = java.util.Map.of();')
needle='return cache.computeIfAbsent(key, ignored -> ExactCosine\n                    .similarity(vectors.get(first), vectors.get(second))\n                    .movePointRight(6).longValueExact());'
assert experimental.count(needle)==1,'Unsupported baseline source; inspect score access before adapting the experiment'
experimental=experimental.replace(needle,needle.replace('return cache.computeIfAbsent','return Math.max(scoreOverrides.getOrDefault(key, Long.MIN_VALUE), cache.computeIfAbsent').replace('.longValueExact());','.longValueExact()));'))
(SRC/'GkgPartitionService.java').write_text(experimental,encoding='utf-8')
for name in ['ExactCosine','StorySubjectCoherence']:
    content=subprocess.check_output(['git','show',source_commit+':engine/src/main/java/com/example/globalnewsenginev1/stories/snapshot/'+name+'.java'],cwd=ROOT).decode()
    (SRC/(name+'.java')).write_text(content,encoding='utf-8')
shutil.copyfile(HERE/'Gem120Replay.java',SRC/'Gem120Replay.java')
classpath_file=next((candidate for candidate in [ROOT/'engine/target/runtime-classpath.txt',ROOT/'target/runtime-classpath.txt'] if candidate.is_file()),None)
if classpath_file is None:
    raise SystemExit('First compile engine and run Maven dependency:build-classpath -Dmdep.outputFile=target/runtime-classpath.txt from engine/')
cp=str(ROOT/'engine/target/classes')+os.pathsep+classpath_file.read_text().strip()
classes=WORK/'classes'
classes.mkdir(exist_ok=True)
subprocess.run(['javac','-proc:none','--release','21','-encoding','UTF-8','-cp',cp,'-d',str(classes),*map(str,SRC.glob('*.java'))],check=True)
(WORK/'classpath.txt').write_text(str(classes)+os.pathsep+cp)
manifest={'gitHead':source_commit,'baselineSourceSha256':hashlib.sha256(source.encode()).hexdigest(),'experimentalSourceSha256':hashlib.sha256(experimental.encode()).hexdigest(),'harnessSha256':hashlib.sha256((HERE/'Gem120Replay.java').read_bytes()).hexdigest(),'changes':['rename class and reuse baseline SnapshotRules type','Scores.get max(original, predeclared qualifying pair override)'],'rarityDocFrequencyInclusive':[2,10],'entityTypes':['person','organization'],'minimumSharedRareEntities':2,'minimumSharedSubcountryLocations':1,'titleCosineMinimum':0.60,'titleCosineMaximumExclusive':0.70,'windowHours':24,'boostTo':0.70}
(WORK/'source-manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(manifest))
