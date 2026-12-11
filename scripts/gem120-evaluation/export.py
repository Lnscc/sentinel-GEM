"""Freeze local GEM-120 datasets using read-only queries; no production connection."""
import hashlib,json,subprocess,datetime
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]/'engine/target/gem120'
ROOT.mkdir(parents=True,exist_ok=True)
endpoint=json.loads(subprocess.check_output(['docker','context','inspect','desktop-linux','--format','{{json .Endpoints.docker.Host}}'],text=True))
if not endpoint.lower().replace('\\','/').startswith('npipe:////./pipe/'):
    raise SystemExit('Export requires a local Docker Desktop named pipe')

def query(sql):
    p=subprocess.run(['docker','--context','desktop-linux','exec','-i','gem122-local-postgres','psql','-X','-q','-A','-t','-U','gne','-d','gem122_seed','-v','ON_ERROR_STOP=1'],input="BEGIN READ ONLY; SET LOCAL statement_timeout='90s';\n"+sql+'\nCOMMIT;',capture_output=True,text=True,encoding='utf-8',check=True,timeout=120)
    return [json.loads(line) for line in p.stdout.splitlines() if line.startswith('{')]

for name,sid,selection in [
 ('snapshot8',8,'ORDER BY i.effective_at,m.article_ref'),
 ('independent',79,"AND i.effective_at > (SELECT snapshot_watermark FROM story_snapshots WHERE id=8) AND NOT EXISTS (SELECT 1 FROM story_snapshot_members old WHERE old.snapshot_id=8 AND old.article_ref=m.article_ref) ORDER BY md5('GEM-120-independent-20261125:' || m.article_ref),m.article_ref LIMIT 6000")]:
    destination=ROOT/name
    destination.mkdir(exist_ok=True)
    sql=f"""
WITH selected AS MATERIALIZED (
 SELECT m.*,i.effective_at,i.effective_at_source,i.title_input_hash
 FROM story_snapshot_members m JOIN story_article_inputs i ON i.id=m.article_input_id
 WHERE m.snapshot_id={sid} AND m.embedding_artifact_id IS NOT NULL
 {selection}
)
SELECT json_build_object(
 'articleInputId',m.article_input_id,'articleRef',m.article_ref,
 'articleInputFingerprint',m.article_input_fingerprint,
 'effectiveAt',to_char(m.effective_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
 'effectiveAtSource',m.effective_at_source,'normalizedTitle',m.normalized_title,
 'titleInputHash',m.title_input_hash,'embeddingArtifactId',m.embedding_artifact_id,
 'vectorHash',m.vector_hash,'vectorBytesBase64',replace(encode(a.vector_bytes,'base64'),E'\\n',''),
 'embeddingDimension',a.embedding_dimension,
 'url',article.canonical_url,'domain',article.domain,
 'people',coalesce(ctx.people,'[]'::json),'organizations',coalesce(ctx.organizations,'[]'::json),
 'locations',coalesce(ctx.locations,'[]'::json),'gkgRecords',coalesce(ctx.records,0))
FROM selected m JOIN story_embedding_artifacts a ON a.id=m.embedding_artifact_id AND a.vector_hash=m.vector_hash
JOIN articles article ON article.url_hash=m.article_ref
LEFT JOIN LATERAL (
 SELECT count(*) records,
 (SELECT json_agg(DISTINCT person ORDER BY person) FROM gdelt_gkg g2 CROSS JOIN LATERAL unnest(g2.persons) person WHERE g2.article_id=article.id AND g2.source_timestamp<=s.snapshot_watermark AND g2.ingested_at<=s.snapshot_watermark AND g2.parsed_at<=s.snapshot_watermark) people,
 (SELECT json_agg(DISTINCT organization ORDER BY organization) FROM gdelt_gkg g2 CROSS JOIN LATERAL unnest(g2.organizations) organization WHERE g2.article_id=article.id AND g2.source_timestamp<=s.snapshot_watermark AND g2.ingested_at<=s.snapshot_watermark AND g2.parsed_at<=s.snapshot_watermark) organizations,
 (SELECT json_agg(DISTINCT (location->>'countryCode') || ':' || (location->>'type') || ':' || (location->>'featureId') ORDER BY (location->>'countryCode') || ':' || (location->>'type') || ':' || (location->>'featureId')) FROM gdelt_gkg g2 CROSS JOIN LATERAL jsonb_array_elements(g2.locations) location WHERE g2.article_id=article.id AND g2.source_timestamp<=s.snapshot_watermark AND g2.ingested_at<=s.snapshot_watermark AND g2.parsed_at<=s.snapshot_watermark AND (location->>'type')::int>1 AND nullif(location->>'featureId','') IS NOT NULL AND nullif(location->>'countryCode','') IS NOT NULL) locations
 FROM gdelt_gkg g WHERE g.article_id=article.id AND g.source_timestamp<=s.snapshot_watermark AND g.ingested_at<=s.snapshot_watermark AND g.parsed_at<=s.snapshot_watermark
)ctx ON true
JOIN story_snapshots s ON s.id={sid}
ORDER BY m.effective_at,m.article_ref;
"""
    # Watermark needs to be in scope for the context lateral.
    sql=sql.replace('LEFT JOIN LATERAL (',f'JOIN story_snapshots s ON s.id={sid}\nLEFT JOIN LATERAL (').replace(f')ctx ON true\nJOIN story_snapshots s ON s.id={sid}',')ctx ON true')
    rows=query(sql)
    out=destination/'inputs.jsonl'
    out.write_text(''.join(json.dumps(r,ensure_ascii=False,separators=(',',':'))+'\n' for r in rows),encoding='utf-8')
    metadata=query(f"SELECT row_to_json(s) FROM story_snapshots s WHERE id={sid};")[0]
    rules=query("SELECT json_build_object('snapshotId',s.id,'snapshotKey',s.snapshot_key,'snapshotInputHash',s.snapshot_input_hash,'versionKey',v.version_key,'dimension',v.embedding_dimension,'windowHours',v.candidate_window_hours,'threshold',v.candidate_similarity_threshold,'searchMode',v.candidate_search_mode,'componentRuleVersion',v.component_rule_version) FROM story_snapshots s JOIN story_clustering_versions v ON v.id=s.clustering_version_id WHERE s.id=8;")[0]
    if sid!=8:
        rules.update(snapshotId=sid,snapshotKey=metadata['snapshot_key'],snapshotInputHash=metadata['snapshot_input_hash'])
    (destination/'rules.json').write_text(json.dumps(rules,indent=2)+'\n',encoding='utf-8')
    manifest={'name':name,'sourceSnapshot':metadata,'selection':selection,'inputs':len(rows),'inputsSha256':hashlib.sha256(out.read_bytes()).hexdigest(),'withGkg':sum(r['gkgRecords']>0 for r in rows),'createdAtUtc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'gkgCutoff':'source_timestamp,ingested_at,parsed_at <= source snapshot watermark','baseline':'unmodified v1.3.0','variant':{'minTitleCosine':0.60,'upliftTo':0.70,'entityDocumentFrequency':[2,10],'minSharedRarePeopleOrOrganizations':2,'minSharedSubcountryLocations':1,'maxTimeHours':24}}
    (destination/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
    print(json.dumps(manifest),flush=True)
old=query("SELECT json_build_object('articleRef',article_ref,'storyId',story_id) FROM story_memberships WHERE clustering_version_id=6 ORDER BY article_ref;")
(ROOT/'snapshot8'/'archived-memberships.json').write_text(json.dumps(old),encoding='utf-8')
