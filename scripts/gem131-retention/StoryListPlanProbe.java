import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Fixed, read-only comparison of the actual list query with one preferred-representative join variant. */
public final class StoryListPlanProbe {
    public static void main(String[] args) throws Exception {
        boolean jitComparison=args.length==1 && "jit".equals(args[0]);
        if(args.length>1 || (args.length==1 && !jitComparison)) throw new IllegalArgumentException("Only optional jit comparison accepted");
        var source=new PGSimpleDataSource();
        source.setURL("jdbc:postgresql://127.0.0.1:5432/gem131_test_20261206");
        source.setUser("gne");source.setPassword("gem130-disposable-local");
        var field=Class.forName("com.example.globalnewsenginev1.stories.query.StoryQueryService")
                .getDeclaredField("STORY_SELECT");
        field.setAccessible(true);
        String current=(String)field.get(null);
        var preferred=Pattern.compile("JOIN articles representative ON representative\\.id = COALESCE\\(\\(\\s*"
                +"SELECT candidate\\.id FROM articles candidate.*?\\), \\(\\s*"
                +"SELECT candidate\\.id FROM story_memberships member",Pattern.DOTALL).matcher(current);
        if(!jitComparison && !preferred.find()) throw new IllegalStateException("Expected current preferred-ID subquery exactly once");
        String bulk=jitComparison?current:preferred.replaceFirst("""
                LEFT JOIN articles preferred_article ON preferred_article.id=stored.representative_article_id
                  AND preferred_article.first_seen_at>=stored.retention_cutoff
                LEFT JOIN story_memberships preferred_member ON preferred_member.story_id=stored.id
                  AND preferred_member.clustering_version_id=stored.clustering_version_id
                  AND preferred_member.current_marker=1 AND preferred_member.article_id=preferred_article.id
                  AND preferred_member.article_ref=preferred_article.url_hash
                JOIN articles representative ON representative.id=COALESCE(
                  CASE WHEN preferred_member.story_id IS NOT NULL THEN preferred_article.id END, (
                    SELECT candidate.id FROM story_memberships member
                """);
        String suffix=" AND story.effective_to>=? AND story.effective_from<?"
                +" ORDER BY story.effective_to DESC,story.public_id ASC LIMIT ? OFFSET ?";
        var json=new ObjectMapper();
        try(var connection=source.getConnection()) {
            connection.setReadOnly(true);connection.setAutoCommit(false);
            var jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
            try {
                if(!"gem131_test_20261206".equals(jdbc.queryForObject("SELECT current_database()",String.class)))
                    throw new IllegalStateException("Wrong database");
                jdbc.execute("SET LOCAL statement_timeout='45s'; SET LOCAL lock_timeout='250ms'");
                var constraints=jdbc.queryForList("""
                        SELECT conname,pg_get_constraintdef(oid) definition FROM pg_constraint
                        WHERE conrelid='public.story_memberships'::regclass AND convalidated
                          AND conname IN ('uq_story_memberships_current','fk_story_memberships_article')
                        ORDER BY conname
                        """);
                if(!constraints.stream().map(row->row.get("conname").toString()).collect(java.util.stream.Collectors.toSet())
                        .equals(Set.of("uq_story_memberships_current","fk_story_memberships_article")))
                    throw new IllegalStateException("Preferred membership uniqueness/FK proof is missing");
                String version=jdbc.queryForObject("SELECT version_key FROM public.story_clustering_versions WHERE id=4 AND status='ACTIVE'",String.class);
                var results=new ArrayList<Map<String,Object>>();
                for(String variant:jitComparison?new String[]{"on","off","off","on"}:new String[]{"current","bulk","bulk","current"}) {
                    if(jitComparison) jdbc.execute("SET LOCAL jit="+variant);
                    long started=System.nanoTime();
                    String plan=jdbc.queryForObject("EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) "+(jitComparison || variant.equals("current")?current:bulk)+suffix,
                            String.class,ts("2026-12-12T00:00:00Z"),version,
                            ts("2026-12-12T00:00:00Z"),ts("2026-12-19T00:00:00Z"),2,0);
                    results.add(Map.of("variant",variant,"seconds",(System.nanoTime()-started)/1e9,"plan",json.readTree(plan)));
                    System.out.println(json.writeValueAsString(Map.of("phase","story-list-plan","result",results.getLast())));
                    System.out.flush();
                }
                System.out.println(json.writeValueAsString(Map.of("phase","story-list-plan-complete","readOnly",true,"constraints",constraints)));
            } finally { connection.rollback(); }
        }
    }
    private static Timestamp ts(String instant) { return Timestamp.from(Instant.parse(instant)); }
}
