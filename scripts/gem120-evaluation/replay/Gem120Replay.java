package com.example.globalnewsenginev1.stories.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Offline experiment. No Spring context, database writes, or publication. */
public final class Gem120Replay {
    static final ObjectMapper JSON = new ObjectMapper().enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    static final Comparator<StorySnapshotRepository.SnapshotInput> ORDER = Comparator
            .comparing(StorySnapshotRepository.SnapshotInput::effectiveAt)
            .thenComparing(StorySnapshotRepository.SnapshotInput::articleRef);
    record Article(StorySnapshotRepository.SnapshotInput input, Set<String> entities, Set<String> locations) {}
    record Prepared(List<Article> articles, Map<Long,Long> boosts, long baselineEdges, long candidatePairs) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("selftest")) { selftest(); return; }
        if (args.length != 4 || !Set.of("prepare","baseline","compare").contains(args[0]))
            throw new IllegalArgumentException("prepare|baseline|compare inputs.jsonl rules.json output-directory, or selftest");
        Path inputFile=Path.of(args[1]), rulesFile=Path.of(args[2]), out=Path.of(args[3]);
        Files.createDirectories(out);
        var rules=rules(JSON.readTree(rulesFile.toFile()));
        Prepared data=prepare(inputFile,out.resolve("candidate-pairs.jsonl"),rules);
        Map<String,Object> manifest=new LinkedHashMap<>();
        manifest.put("inputsSha256",sha(inputFile)); manifest.put("rulesSha256",sha(rulesFile));
        manifest.put("articleCount",data.articles().size()); manifest.put("baselineTitleEdges",data.baselineEdges());
        manifest.put("titleCandidatesAtLeast060",data.candidatePairs()); manifest.put("qualifyingBoostPairs",data.boosts().size());
        manifest.put("rarityDocFrequencyInclusive",List.of(2,10)); manifest.put("windowHours",24);
        manifest.put("titleCosineMinimum",0.60); manifest.put("titleCosineMaximumExclusive",0.70);
        manifest.put("boostTo",0.70); manifest.put("minimumSharedRareEntities",2); manifest.put("minimumSharedSubcountryLocations",1);
        if (!args[0].equals("prepare")) {
            var inputs=data.articles().stream().map(Article::input).toList();
            var baseline=StoryPartitionService.partition(rules,inputs,false);
            JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("baseline.json").toFile(),groups(baseline));
            if (args[0].equals("baseline")) {
                manifest.put("baselineGroups",baseline.components().size());
                manifest.put("baselineSha256",sha(out.resolve("baseline.json")));
                JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("manifest.json").toFile(),manifest);
                System.out.println(JSON.writeValueAsString(manifest));
                return;
            }
            var experimental=experimental(rules);
            GkgPartitionService.scoreOverrides=data.boosts();
            var variant=GkgPartitionService.partition(experimental,inputs,false);
            JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("gkg.json").toFile(),groups(variant));
            GkgPartitionService.scoreOverrides=Map.of();
            var empty=GkgPartitionService.partition(experimental,inputs,false);
            boolean emptyMatches=groups(baseline).equals(groups(empty));
            if (!emptyMatches) throw new AssertionError("Empty GKG changes baseline partition");
            GkgPartitionService.scoreOverrides=data.boosts();
            List<StorySnapshotRepository.SnapshotInput> reversed=new ArrayList<>(inputs);
            Collections.reverse(reversed);
            var repeat=GkgPartitionService.partition(experimental,reversed,false);
            boolean deterministic=groups(variant).equals(groups(repeat));
            if (!deterministic) throw new AssertionError("Partition differs with reversed inputs");
            manifest.put("emptyContextMatchesBaseline",emptyMatches); manifest.put("deterministicWithReversedInputs",deterministic);
            manifest.put("baselineGroups",baseline.components().size()); manifest.put("gkgGroups",variant.components().size());
            manifest.put("baselineSha256",sha(out.resolve("baseline.json"))); manifest.put("gkgSha256",sha(out.resolve("gkg.json")));
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(out.resolve("manifest.json").toFile(),manifest);
        System.out.println(JSON.writeValueAsString(manifest));
    }

    static Prepared prepare(Path file, Path candidates, StoryPartitionService.SnapshotRules rules) throws Exception {
        List<Article> articles=new ArrayList<>();
        try (var lines=Files.lines(file)) {
            for (String line:(Iterable<String>)lines::iterator) {
                if (line.isBlank()) continue;
                JsonNode n=JSON.readTree(line);
                byte[] bytes=n.hasNonNull("vectorBytesBase64")?Base64.getDecoder().decode(n.get("vectorBytesBase64").asText()):HexFormat.of().parseHex(n.get("vectorBytesHex").asText());
                var input=new StorySnapshotRepository.SnapshotInput(n.get("articleInputId").asLong(),n.get("articleRef").asText(),n.get("articleInputFingerprint").asText(),Instant.parse(n.get("effectiveAt").asText()),n.path("effectiveAtSource").asText("publishedAt"),n.get("normalizedTitle").asText(),n.get("titleInputHash").asText(),n.get("embeddingArtifactId").asLong(),n.get("vectorHash").asText(),bytes,n.get("embeddingDimension").asInt());
                Set<String> entities=new TreeSet<>();
                for (String type:List.of("people","organizations")) for (JsonNode v:n.path(type)) {
                    String value=Normalizer.normalize(v.asText(),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip().replaceAll("\\s+"," ");
                    if (!value.isBlank()) entities.add((type.equals("people")?"person:":"organization:")+value);
                }
                Set<String> places=new TreeSet<>();
                for (JsonNode v:n.path("locations")) if (!v.asText().isBlank()) places.add(v.asText());
                articles.add(new Article(input,entities,places));
            }
        }
        articles.sort(Comparator.comparing(Article::input,ORDER));
        if (articles.stream().map(a->a.input().articleRef()).distinct().count()!=articles.size()) throw new IllegalArgumentException("Duplicate article reference");
        Map<String,Integer> frequencies=new HashMap<>();
        for (Article a:articles) for(String e:a.entities()) frequencies.merge(e,1,Integer::sum);
        List<Set<String>> rare=articles.stream().map(a->{Set<String> s=new TreeSet<String>(); for(String e:a.entities())if(frequencies.get(e)>=2 && frequencies.get(e)<=10)s.add(e);return s;}).toList();
        List<float[]> vectors=articles.stream().map(a->ExactCosine.decode(a.input().vectorBytes(),rules.dimension(),a.input().vectorHash())).toList();
        Map<Long,Long> boosts=new HashMap<>();
        long baselineEdges=0,candidateCount=0;
        try(BufferedWriter writer=Files.newBufferedWriter(candidates)) {
            for(int i=0;i<articles.size();i++) for(int j=i+1;j<articles.size();j++) {
                var a=articles.get(i).input(); var b=articles.get(j).input();
                if(Duration.between(a.effectiveAt(),b.effectiveAt()).compareTo(Duration.ofHours(24))>0) break;
                long score=ExactCosine.similarity(vectors.get(i),vectors.get(j)).movePointRight(6).longValueExact();
                if(score<600_000) continue;
                candidateCount++; if(score>=700_000) baselineEdges++;
                Set<String> sharedEntities=new TreeSet<>(rare.get(i)); sharedEntities.retainAll(rare.get(j));
                Set<String> places=new TreeSet<>(articles.get(i).locations());places.retainAll(articles.get(j).locations());
                boolean eligible=score<700_000 && sharedEntities.size()>=2 && !places.isEmpty();
                if(eligible) boosts.put(((long)i<<32)|j,700_000L);
                writer.write(JSON.writeValueAsString(Map.of("a",a.articleRef(),"b",b.articleRef(),"scoreMicros",score,"eligible",eligible,"sharedRareEntities",sharedEntities,"sharedLocations",places)));writer.newLine();
            }
        }
        return new Prepared(List.copyOf(articles),Map.copyOf(boosts),baselineEdges,candidateCount);
    }
    static StoryPartitionService.SnapshotRules rules(JsonNode n) {
        return new StoryPartitionService.SnapshotRules(n.get("snapshotId").asLong(),n.get("snapshotKey").asText(),n.get("snapshotInputHash").asText(),n.get("versionKey").asText(),n.get("dimension").asInt(),n.get("windowHours").asInt(),new BigDecimal(n.get("threshold").asText()),n.get("searchMode").asText(),n.get("componentRuleVersion").asText());
    }
    static StoryPartitionService.SnapshotRules experimental(StoryPartitionService.SnapshotRules r) {
        return r;
    }
    static List<Map<String,Object>> groups(StoryPartitionService.Partition p) {
        return p.components().stream().map(c->Map.<String,Object>of("medoid",c.medoidArticleRef(),"members",c.members().stream().map(StoryPartitionService.MemberEvidence::articleRef).sorted().toList())).sorted(Comparator.comparing(m->m.get("members").toString())).toList();
    }
    static List<Map<String,Object>> groups(GkgPartitionService.Partition p) {
        return p.components().stream().map(c->Map.<String,Object>of("medoid",c.medoidArticleRef(),"members",c.members().stream().map(GkgPartitionService.MemberEvidence::articleRef).sorted().toList())).sorted(Comparator.comparing(m->m.get("members").toString())).toList();
    }
    static String sha(Path path) throws Exception {return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));}
    static void selftest() throws Exception {
        List<StorySnapshotRepository.SnapshotInput> inputs=new ArrayList<>();
        float[][] values={{1,0},{.65f,(float)Math.sqrt(1-.65*.65)}};
        for(int i=0;i<2;i++) {
            byte[] bytes=ByteBuffer.allocate(8).putFloat(values[i][0]).putFloat(values[i][1]).array();
            String hash=StorySnapshotCanonicalizer.sha256(bytes);
            inputs.add(new StorySnapshotRepository.SnapshotInput(i,"article"+i,"fingerprint",Instant.parse("2026-01-01T00:00:00Z"),"publishedAt","A report about a specific event","titlehash",i,hash,bytes,2));
        }
        var r=new StoryPartitionService.SnapshotRules(8,"key","hash","v1.3",2,24,new BigDecimal("0.700000"),"exact-cosine-radius-v1","complete-linkage-template-coherent-v2");
        var baseline=StoryPartitionService.partition(r,inputs,false);
        if(baseline.components().size()!=2) throw new AssertionError("Baseline fixture not separate");
        GkgPartitionService.scoreOverrides=Map.of(1L,700_000L);
        var joined=GkgPartitionService.partition(experimental(r),inputs,false);
        if(joined.components().size()!=1) throw new AssertionError("Qualifying score not boosted");
        GkgPartitionService.scoreOverrides=Map.of();
        if(!groups(baseline).equals(groups(GkgPartitionService.partition(experimental(r),inputs,false)))) throw new AssertionError("Empty context not neutral");
        System.out.println("selftest passed: baseline separation, score uplift, empty-context neutrality");
    }
}
