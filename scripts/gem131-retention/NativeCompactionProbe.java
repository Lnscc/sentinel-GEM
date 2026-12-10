package com.example.globalnewsenginev1.stories.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Local fixture only; freezes/publications are synthetic, compaction/preparation are real application code. */
public final class NativeCompactionProbe {
    private static final String DATABASE="gem131_test_20261206";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int STATES=8, ARTICLE_PAGE=5000, NATIVE_BATCH=5000, CALLS_PER_POLL=32;
    private static final class State {
        final long id;
        boolean prepared,complete;
        int preparationCalls,nativeCalls;
        double preparationWall,preparationVirtualStart=-1,preparationVirtualEnd;
        double nativeWall,nativeVirtualStart=-1,nativeVirtualEnd;
        State(long id) { this.id=id; }
    }

    public static void main(String[] args) throws Exception {
        if(args.length<3 || args.length>5) throw new IllegalArgumentException("templateSnapshotId probeBaseId firstPublicationUtc [maxNativeCalls<=512] [finish-existing]");
        long template=Long.parseLong(args[0]),base=Long.parseLong(args[1]);
        int maximum=args.length>=4?Integer.parseInt(args[3]):512;
        boolean finish=args.length==5 && "finish-existing".equals(args[4]);
        if(args.length==5 && !finish) throw new IllegalArgumentException("Unknown native probe mode");
        if(base<2_000_000_000_000L || base>Long.MAX_VALUE-STATES || maximum<1 || maximum>512)
            throw new IllegalArgumentException("Probe ID range or work limit is unsafe");
        Instant first=Instant.parse(args[2]),now=first.plus(Duration.ofMinutes(36)),cutoff=now.minus(Duration.ofMinutes(30));
        var source=new PGSimpleDataSource();
        source.setURL("jdbc:postgresql://127.0.0.1:5432/"+DATABASE);
        source.setUser("gne"); source.setPassword("gem130-disposable-local");
        var jdbc=new JdbcTemplate(source);
        if(!DATABASE.equals(jdbc.queryForObject("SELECT current_database()",String.class))) throw new IllegalStateException("Wrong database");
        if(!"public".equals(jdbc.queryForObject("SELECT current_schema()",String.class))) throw new IllegalStateException("Expected public fixture schema");
        long version=jdbc.queryForObject("SELECT clustering_version_id FROM story_snapshots WHERE id=?",Long.class,template);
        if(version!=4) throw new IllegalStateException("Expected active fixture version 4");
        if(!finish) for(String table:List.of("story_snapshots","story_processing_runs","story_publish_commits"))
            if(jdbc.queryForObject("SELECT coalesce(max(id),0) FROM "+table,Long.class)>=base) throw new IllegalStateException("Probe IDs must be above all existing IDs");
        long rows=jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",Long.class,template);
        if(rows<500_000) throw new IllegalStateException("Peak-size full template required");
        var manager=new DataSourceTransactionManager(source);
        var retention=new StorySnapshotRetention(jdbc,manager,Duration.ofMinutes(30),NATIVE_BATCH,CALLS_PER_POLL,
                Duration.ofSeconds(2),Duration.ofMillis(250),Duration.ofSeconds(5));
        // Reuse the actual read-only eligibility query, including commit/release/recent-run protections.
        var nextSnapshot=StorySnapshotRetention.class.getDeclaredMethod("nextSnapshot",long.class,Instant.class);
        nextSnapshot.setAccessible(true);
        if(finish) {
            finishExisting(jdbc,retention,nextSnapshot,template,base,first,cutoff,rows,maximum);
            return;
        }
        if(nextSnapshot.invoke(retention,version,cutoff)!=null)
            throw new IllegalStateException("An existing eligible state would contaminate this probe");
        long priorFullStates=jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT snapshot_id FROM story_snapshot_members
                WHERE snapshot_id>=2000000000000 AND snapshot_id<2000000000008 AND snapshot_id<?
                GROUP BY snapshot_id HAVING count(*)=?) previous
                """,Long.class,base,rows);
        var states=new ArrayList<State>();
        for(int i=0;i<STATES;i++) states.add(new State(base+i));
        emit(Map.of("phase","native-probe-start","templateSnapshot",template,"membersPerState",rows,
                "firstPublicationUtc",first.toString(),"fixedNowUtc",now.toString(),"fixedEligibilityCutoffUtc",cutoff.toString(),
                "fixtureHasAssignments",false,"realPublicationPipeline",false,"preExistingProbeFullStates",priorFullStates,
                "storage",storage(jdbc,base)));
        var setup=new TransactionTemplate(manager); setup.setTimeout(600);
        double setupSeconds=0;
        for(int i=0;i<STATES;i++) {
            long id=base+i; Instant published=first.plusSeconds(i*300L);
            long began=System.nanoTime();
            setup.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL statement_timeout='300s'");
                jdbc.query("SELECT pg_advisory_xact_lock(?)",rs -> null,version);
                jdbc.update("""
                        INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at)
                        VALUES(?,4,encode(sha256(convert_to('gem131-native-snapshot:'||?::text,'UTF8')),'hex'),?,
                          encode(sha256(convert_to('gem131-native-input:'||?::text,'UTF8')),'hex'),?)
                        """,id,id,ts(published),id,ts(published));
                // Insert before the run exists: ordinary snapshot immutability guards remain enabled.
                jdbc.update("""
                        INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,
                          article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
                        SELECT ?,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,
                          embedding_artifact_id,vector_hash,normalized_title FROM story_snapshot_members WHERE snapshot_id=?
                        """,id,template);
                long fence=jdbc.queryForObject("SELECT coalesce(max(fencing_token),0)+1 FROM story_processing_runs WHERE clustering_version_id=4",Long.class);
                jdbc.update("""
                        INSERT INTO story_processing_runs(id,run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,
                          started_at,completed_at,read_article_count,changed_article_count)
                        VALUES(?,encode(sha256(convert_to('gem131-native-run:'||?::text,'UTF8')),'hex'),4,?,'INCREMENTAL','SUCCEEDED',?,?,?, ?,0)
                        """,id,id,id,fence,ts(published),ts(published),rows);
                jdbc.update("""
                        INSERT INTO story_publish_commits(id,publish_key,clustering_version_id,snapshot_id,run_id,fencing_token,published_at)
                        VALUES(?,encode(sha256(convert_to('gem131-native-publish:'||?::text,'UTF8')),'hex'),4,?,?,?,?)
                        """,id,id,id,id,fence,ts(published));
            });
            double elapsed=seconds(began); setupSeconds+=elapsed;
            emit(Map.of("phase","native-probe-full-copy","snapshotId",id,"members",rows,"seconds",elapsed));
        }
        emit(Map.of("phase","native-probe-eight-full-peak","setupSeconds",setupSeconds,"storage",storage(jdbc,base)));

        // Measure the real keyset/bitmap preparation on an eight-state cold backlog.
        // This is a separate worker budget, not a simultaneous producer/maintenance scheduler simulation.
        var sets=new SnapshotArticleSets(jdbc);
        var preparation=new TransactionTemplate(manager); preparation.setTimeout(2);
        int pages=0,polls=0,yields=0; double preparationVirtual=10.0;
        while(states.stream().anyMatch(state -> !state.prepared)) {
            if(pages>=4096) throw new IllegalStateException("Backfill preparation work limit exceeded");
            polls++; int thisPoll=0; long pollBegan=System.nanoTime();
            while(thisPoll<16 && seconds(pollBegan)<1) {
                State state=states.reversed().stream().filter(candidate -> !candidate.prepared).findFirst().orElse(null);
                if(state==null) break;
                if(state.preparationVirtualStart<0) state.preparationVirtualStart=preparationVirtual+seconds(pollBegan);
                long began=System.nanoTime(); pages++;thisPoll++;state.preparationCalls++;
                try {
                    state.prepared=Boolean.TRUE.equals(preparation.execute(status -> {
                        jdbc.execute("SET LOCAL statement_timeout='1s'; SET LOCAL lock_timeout='50ms'");
                        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)",Boolean.class,version)))
                            throw new CannotAcquireLockException("Version maintenance lock is busy");
                        return sets.prepareBatch(state.id,ARTICLE_PAGE);
                    }));
                } catch(QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException yielded) {
                    yields++; double elapsed=seconds(began);state.preparationWall+=elapsed;
                    emit(Map.of("phase","native-probe-prepare-yield","snapshotId",state.id,"poll",polls,"seconds",elapsed,"type",yielded.getClass().getSimpleName()));
                    break;
                }
                double elapsed=seconds(began);state.preparationWall+=elapsed;
                state.preparationVirtualEnd=preparationVirtual+seconds(pollBegan);
                emit(Map.of("phase","native-probe-prepare-page","snapshotId",state.id,"poll",polls,"seconds",elapsed,"complete",state.prepared));
            }
            preparationVirtual+=seconds(pollBegan);
            if(states.stream().anyMatch(state -> !state.prepared)) preparationVirtual+=1;
        }
        emit(Map.of("phase","native-probe-prepared","calls",pages,"polls",polls,"yielded",yields,
                "virtualSecondsIncludingInitialDelay",preparationVirtual,"beforeThirtyMinuteGrace",preparationVirtual<1800,
                "storage",storage(jdbc,base)));

        int calls=0,nativePolls=0,nativeYields=0;double virtual=0;
        while(!states.get(0).complete || !states.get(1).complete) {
            if(calls>=maximum) break;
            nativePolls++;
            for(int attempt=0;attempt<CALLS_PER_POLL && calls<maximum;attempt++) {
                State state=states.get(states.get(0).complete?1:0);
                if(state.nativeVirtualStart<0) state.nativeVirtualStart=virtual;
                state.nativeCalls++;
                long began=System.nanoTime();calls++;
                StorySnapshotRetention.Batch batch;
                try { batch=retention.compactBatch(version,cutoff); }
                catch(QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException yielded) {
                    nativeYields++;double elapsed=seconds(began);state.nativeWall+=elapsed;virtual+=elapsed;
                    state.nativeVirtualEnd=virtual;
                    emit(Map.of("phase","native-probe-compact-yield","snapshotId",state.id,"call",calls,"poll",nativePolls,"seconds",elapsed,"virtualSeconds",virtual,"type",yielded.getClass().getSimpleName()));
                    break; // Production yields this version until the next fixed-delay poll.
                }
                double elapsed=seconds(began);
                if(batch==null) throw new IllegalStateException("Eligible probe states disappeared before completion");
                if(batch.snapshotId()!=state.id) throw new IllegalStateException("Native compactor selected a state outside the expected probe order");
                state.nativeWall+=elapsed;virtual+=elapsed;
                state.complete=batch.complete();state.nativeVirtualEnd=virtual;
                emit(Map.of("phase","native-probe-compact-batch","snapshotId",state.id,"call",calls,"poll",nativePolls,
                        "seconds",elapsed,"removedMembers",batch.removedMembers(),"removedPairs",batch.removedPairs(),
                        "complete",batch.complete(),"virtualSeconds",virtual));
                if(states.get(0).complete && states.get(1).complete) break;
            }
            if(!states.get(0).complete || !states.get(1).complete) virtual+=60;
        }
        var perState=new ArrayList<Map<String,Object>>();
        boolean ratePass=true;
        for(int i=0;i<STATES;i++) {
            State state=states.get(i); var result=new LinkedHashMap<String,Object>();
            result.put("snapshotId",state.id);result.put("eligible",i<2);result.put("prepared",state.prepared);
            result.put("preparationCalls",state.preparationCalls);result.put("preparationWallSeconds",state.preparationWall);
            result.put("preparationVirtualStartSeconds",state.preparationVirtualStart);
            result.put("preparationVirtualEndSeconds",state.preparationVirtualEnd);
            result.put("nativeCalls",state.nativeCalls);result.put("nativeWallSeconds",state.nativeWall);result.put("complete",state.complete);
            if(i<2) {
                double elapsed=state.nativeVirtualEnd-state.nativeVirtualStart;
                result.put("nativeVirtualCompletionSeconds",elapsed);
                ratePass &= state.complete && elapsed<=300;
            }
            perState.add(result);
        }
        boolean sixFulls=jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id>=? AND snapshot_id<?",Long.class,base+2,base+STATES)==rows*6;
        boolean oldRowsCleared=jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id>=? AND snapshot_id<?",Long.class,base,base+2)==0;
        boolean archiveCardinalityPreserved=jdbc.queryForObject("""
                SELECT count(*) FROM story_snapshot_retention WHERE snapshot_id>=? AND snapshot_id<?
                  AND completed_at IS NOT NULL AND cardinality(article_id_deltas)=?
                """,Long.class,base,base+2,rows)==2;
        boolean archiveIdsPreserved=jdbc.queryForObject("""
                SELECT count(*) FROM story_snapshot_retention archived
                JOIN story_snapshot_retention original ON original.snapshot_id=?
                WHERE archived.snapshot_id>=? AND archived.snapshot_id<?
                  AND archived.article_id_deltas=original.article_id_deltas
                """,Long.class,template,base,base+2)==2;
        var result=new LinkedHashMap<String,Object>();
        result.put("phase","native-probe-result");result.put("membersPerState",rows);result.put("states",perState);
        result.put("preExistingProbeFullStates",priorFullStates);
        result.put("nativeCalls",calls);result.put("nativePolls",nativePolls);result.put("nativeYields",nativeYields);
        result.put("nativeVirtualTotalSeconds",virtual);result.put("preparationVirtualSeconds",preparationVirtual);
        result.put("preparationFitsThirtyMinutes",preparationVirtual<1800);result.put("bothStatesCompactWithinFiveMinutes",ratePass);
        result.put("sixYoungFullStatesPreserved",sixFulls);result.put("storage",storage(jdbc,base));
        result.put("eligibleFullStatesCleared",oldRowsCleared);
        result.put("archivedArticleCardinalityPreserved",archiveCardinalityPreserved);
        result.put("archivedArticleIdsPreserved",archiveIdsPreserved);
        result.put("limitations",List.of("Synthetic publications, zero assignment/pair evidence; no parser, provider or clustering throughput claim.",
                "Backfill and compactor are measured separately; shared-scheduler interference from each other or seven-day cleanup is not simulated.",
                "Preparation virtual timing treats eight existing states as a cold backlog, not a live publication arrival simulation.",
                "Probe IDs exceed ordinary cohort IDs: do not append more cohorts to this copy because publication ordering uses IDs.",
                "Any preExistingProbeFullStates remain additional baseline storage; a repeated peak includes those old full states as well as the eight new ones.",
                "No cold native-only run: without background article-set preparation, two full scans at 5000 rows/call need roughly twice the deletion calls.",
                "Physical sizes include old cohort full snapshots; deletes alone do not release relation files to the filesystem."));
        emit(result);
        if(!ratePass || !sixFulls || !oldRowsCleared || !archiveCardinalityPreserved || !archiveIdsPreserved || preparationVirtual>=1800) System.exit(2);
    }

    /** Finish only the two interrupted original fixture states; never reset or recreate evidence. */
    private static void finishExisting(JdbcTemplate jdbc,StorySnapshotRetention retention,
            java.lang.reflect.Method nextSnapshot,long template,long base,Instant first,Instant cutoff,
            long rows,int maximum) throws Exception {
        if(base!=2_000_000_000_000L || !first.equals(Instant.parse("2026-12-19T00:00:00Z")) || maximum>256)
            throw new IllegalArgumentException("Finish-existing is restricted to the original day-14 fixture and <=256 calls");
        long exact=jdbc.queryForObject("""
                SELECT count(*) FROM generate_series(0,7) slot(n)
                JOIN story_snapshots snapshot ON snapshot.id=?+slot.n
                JOIN story_processing_runs run ON run.id=snapshot.id AND run.snapshot_id=snapshot.id
                JOIN story_publish_commits publication ON publication.id=snapshot.id
                  AND publication.snapshot_id=snapshot.id AND publication.run_id=run.id
                WHERE snapshot.clustering_version_id=4 AND run.clustering_version_id=4 AND publication.clustering_version_id=4
                  AND snapshot.snapshot_key=encode(sha256(convert_to('gem131-native-snapshot:'||snapshot.id::text,'UTF8')),'hex')
                  AND snapshot.snapshot_input_hash=encode(sha256(convert_to('gem131-native-input:'||snapshot.id::text,'UTF8')),'hex')
                  AND run.run_key=encode(sha256(convert_to('gem131-native-run:'||snapshot.id::text,'UTF8')),'hex')
                  AND publication.publish_key=encode(sha256(convert_to('gem131-native-publish:'||snapshot.id::text,'UTF8')),'hex')
                  AND snapshot.snapshot_watermark=?::timestamptz+slot.n*INTERVAL '5 minutes'
                  AND snapshot.created_at=snapshot.snapshot_watermark AND run.started_at=snapshot.created_at
                  AND run.completed_at=snapshot.created_at AND publication.published_at=snapshot.created_at
                  AND run.status='SUCCEEDED' AND run.run_mode='INCREMENTAL' AND run.retry_of_run_id IS NULL
                  AND run.read_article_count=? AND run.changed_article_count=0 AND run.fencing_token=publication.fencing_token
                  AND NOT EXISTS(SELECT 1 FROM story_processing_runs other WHERE other.snapshot_id=snapshot.id AND other.id<>run.id)
                  AND NOT EXISTS(SELECT 1 FROM story_publish_commits other WHERE other.snapshot_id=snapshot.id AND other.id<>publication.id)
                """,Long.class,base,ts(first),rows);
        if(exact!=STATES) throw new IllegalStateException("Original eight-state fixture identity differs");
        if(!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM story_snapshots snapshot JOIN story_snapshot_retention archive ON archive.snapshot_id=snapshot.id
                WHERE snapshot.id=? AND snapshot.id=1014288000000+(SELECT id FROM gem131_seed.story_snapshots)
                  AND snapshot.snapshot_watermark='2026-12-18T23:59:59.999Z'::timestamptz
                  AND archive.completed_at IS NOT NULL AND cardinality(archive.article_id_deltas)=?)
                """,Boolean.class,template,rows))) throw new IllegalStateException("Final day-14 template differs");
        requireYoungFullStates(jdbc,base,rows);
        if(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM story_assignment_decisions WHERE snapshot_id>=? AND snapshot_id<?)
                  OR EXISTS(SELECT 1 FROM story_pair_decisions WHERE snapshot_id>=? AND snapshot_id<?)
                """,Boolean.class,base,base+STATES,base,base+STATES)))
            throw new IllegalStateException("Original zero-evidence fixture has assignment/pair rows");
        emit(Map.of("phase","native-finish-start","membersPerState",rows,"maximumCalls",maximum,
                "fixedEligibilityCutoffUtc",cutoff.toString(),"storage",storage(jdbc,base)));
        int calls=0,yields=0;
        long began=System.nanoTime();
        while(calls<maximum) {
            Long selected=(Long)nextSnapshot.invoke(retention,4L,cutoff);
            if(selected==null) break;
            if(selected!=base && selected!=base+1) throw new IllegalStateException("Unrelated snapshot would be compacted");
            calls++;
            try {
                var batch=retention.compactBatch(4L,cutoff);
                if(batch==null || batch.snapshotId()!=selected) throw new IllegalStateException("Fixture selection changed");
                emit(Map.of("phase","native-finish-batch","call",calls,"snapshotId",batch.snapshotId(),
                        "removedMembers",batch.removedMembers(),"removedPairs",batch.removedPairs(),"complete",batch.complete()));
            } catch(QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException yielded) {
                yields++;
                emit(Map.of("phase","native-finish-yield","call",calls,"type",yielded.getClass().getSimpleName()));
            }
        }
        requireYoungFullStates(jdbc,base,rows);
        boolean cleared=jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id>=? AND snapshot_id<?",Long.class,base,base+2)==0;
        boolean archives=jdbc.queryForObject("""
                SELECT count(*) FROM story_snapshot_retention archive
                JOIN story_snapshot_retention original ON original.snapshot_id=?
                WHERE archive.snapshot_id>=? AND archive.snapshot_id<? AND archive.completed_at IS NOT NULL
                  AND cardinality(archive.article_id_deltas)=? AND archive.article_id_deltas=original.article_id_deltas
                """,Long.class,template,base,base+2,rows)==2;
        emit(Map.of("phase","native-finish-result","calls",calls,"yielded",yields,"seconds",seconds(began),
                "eligibleFullStatesCleared",cleared,"archivedArticleIdsPreserved",archives,
                "sixYoungFullStatesPreserved",true,"storage",storage(jdbc,base),
                "limitation","Continuation of a failed fixture, not a fresh throughput measurement."));
        if(!cleared || !archives) throw new IllegalStateException("Original fixture did not finish within its work limit");
    }

    private static void requireYoungFullStates(JdbcTemplate jdbc,long base,long rows) {
        long full=jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT snapshot_id FROM story_snapshot_members
                WHERE snapshot_id>=? AND snapshot_id<? GROUP BY snapshot_id HAVING count(*)=?) young
                """,Long.class,base+2,base+STATES,rows);
        if(full!=6) throw new IllegalStateException("Six young full fixture states differ");
    }

    private static Map<String,Object> storage(JdbcTemplate jdbc,long base) {
        var result=new LinkedHashMap<String,Object>();
        result.put("databaseBytes",jdbc.queryForObject("SELECT pg_database_size(current_database())",Long.class));
        result.put("applicationRelationBytes",jdbc.queryForObject("SELECT coalesce(sum(pg_total_relation_size(relid)),0) FROM pg_stat_user_tables WHERE schemaname='public'",Long.class));
        result.put("walAllocatedBytes",jdbc.queryForObject("SELECT coalesce(sum(size),0) FROM pg_ls_waldir()",Long.class));
        result.put("memberHeapBytes",jdbc.queryForObject("SELECT pg_relation_size('story_snapshot_members')",Long.class));
        result.put("memberIndexBytes",jdbc.queryForObject("SELECT pg_indexes_size('story_snapshot_members')",Long.class));
        result.put("memberTotalBytes",jdbc.queryForObject("SELECT pg_total_relation_size('story_snapshot_members')",Long.class));
        result.put("probeRows",jdbc.queryForList("SELECT snapshot_id,count(*) AS members FROM story_snapshot_members WHERE snapshot_id>=? AND snapshot_id<? GROUP BY snapshot_id ORDER BY snapshot_id",base,base+STATES));
        result.put("probeArchiveRows",jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention WHERE snapshot_id>=? AND snapshot_id<?",Long.class,base,base+STATES));
        return result;
    }
    private static Timestamp ts(Instant value) { return Timestamp.from(value); }
    private static double seconds(long started) { return (System.nanoTime()-started)/1e9; }
    private static void emit(Object value) throws Exception { System.out.println(JSON.writeValueAsString(value)); System.out.flush(); }
}
