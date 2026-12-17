package com.example.globalnewsenginev1.stories.snapshot;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

final class StoryIncrementalPairSearch {

    private final StorySnapshotRepository.ClusteringVersion version;
    private final List<StorySnapshotRepository.SnapshotInput> inputs;
    private final StorySnapshotRepository.PagedInputs paged;
    private Long[] vectorIds;
    private static final int PAGE_SIZE = 1024;
    private static final int MAX_SCORES = 6 * 1024 * 1024;
    private final Map<Long, Integer> pageById = new HashMap<>();
    private final Map<StorySnapshotRepository.SnapshotInput, Integer> candidateIndex = new IdentityHashMap<>();
    private final LinkedHashMap<Integer, Map<Long, Vector>> pages = new LinkedHashMap<>(8, .75f, true);
    private final Map<Long, Scores> scoresById = new HashMap<>();
    private final Map<String, Vector> vectors = new HashMap<>();
    private final LinkedHashSet<StorySnapshotService.PairDecision> evidence = new LinkedHashSet<>();
    private final Duration window;
    private final long threshold;
    private long comparedPairs;

    StoryIncrementalPairSearch(StorySnapshotRepository.ClusteringVersion version,
                               List<StorySnapshotRepository.SnapshotInput> inputs) {
        this.paged = inputs instanceof StorySnapshotRepository.PagedInputs p ? p : null;
        if (paged != null) indexPages(paged.vectorIds);
        this.version = version;
        this.inputs = inputs;
        this.window = Duration.ofHours(version.windowHours());
        this.threshold = version.threshold().movePointRight(6).longValueExact();
    }

    float[] vector(StorySnapshotRepository.SnapshotInput input) {
        return searchVector(input).values();
    }

    private Vector searchVector(StorySnapshotRepository.SnapshotInput input) {
        if (paged != null) {
            if (input.embeddingDimension() != version.dimension()) {
                throw new ExactCosine.InvalidVectorException("DIMENSION_MISMATCH", "Snapshot vector dimension differs");
            }
            int page = pageById.get(input.articleInputId());
            var current = pages.computeIfAbsent(page, this::loadPage);
            if (pages.size() > 8) pages.pollFirstEntry();
            return current.get(input.articleInputId());
        }
        Vector vector = vectors.get(input.articleRef());
        if (vector == null) {
            if (input.embeddingDimension() != version.dimension()) {
                throw new ExactCosine.InvalidVectorException("DIMENSION_MISMATCH",
                        "Artifact dimension differs from clustering version for " + input.articleRef());
            }
            float[] values = input.decodedVector() != null ? input.decodedVector()
                    : ExactCosine.decode(input.vectorBytes(), version.dimension(), input.vectorHash());
            vector = new Vector(values, ExactCosine.norm(values));
            vectors.put(input.articleRef(), vector);
        }
        return vector;
    }

    private void indexPages(Long[] ids) {
        pages.clear();
        pageById.clear();
        vectorIds = ids;
        for (int i = 0; i < ids.length; i++) pageById.put(ids[i], i / PAGE_SIZE);
    }

    // Group order differs from chronological order. Pack only the affected members
    // into sequential pages rather than re-reading full windows for sparse evidence.
    void prepareEvidence(Collection<List<StorySnapshotRepository.SnapshotInput>> groups) {
        if (paged == null) return;
        scoresById.clear();
        candidateIndex.clear();
        indexPages(groups.stream().flatMap(List::stream)
                .map(StorySnapshotRepository.SnapshotInput::articleInputId).toArray(Long[]::new));
    }

    private Map<Long, Vector> loadPage(int page) {
        int start = page * PAGE_SIZE;
        var ids = Arrays.copyOfRange(vectorIds, start, Math.min(start + PAGE_SIZE, vectorIds.length));
        var result = new HashMap<Long, Vector>();
        paged.loader.apply(ids).forEach((id, values) -> result.put(id, new Vector(values, ExactCosine.norm(values))));
        return result;
    }

    private record Scores(int start, double[] values) {}

    // Compare overlapping windows together, but apply assignments in original order.
    // 48 MiB for scores plus a single row if a window alone exceeds the budget.
    void prepareScores(List<StorySnapshotRepository.SnapshotInput> changes, int from) {
        if (paged == null || scoresById.containsKey(changes.get(from).articleInputId())) return;
        scoresById.clear();
        candidateIndex.clear();
        int remaining = MAX_SCORES;
        List<Vector> queries = new ArrayList<>();
        List<Scores> rows = new ArrayList<>();
        for (int i = from; i < changes.size() && rows.size() < 128; i++) {
            var input = changes.get(i);
            int start = lowerBound(input.effectiveAt().minus(window));
            int end = lowerBound(input.effectiveAt().plus(window).plusNanos(1));
            if (end - start > remaining && !rows.isEmpty()) break;
            remaining -= end - start;
            var row = new Scores(start, new double[end - start]);
            scoresById.put(input.articleInputId(), row);
            rows.add(row);
            queries.add(searchVector(input));
        }
        // Scan each candidate page once for this batch, including gaps between windows.
        int last = rows.getLast().start + rows.getLast().values.length;
        for (int j = rows.getFirst().start; j < last; j++) {
            Vector candidate = null;
            for (int i = 0; i < rows.size(); i++) {
                Scores row = rows.get(i);
                int offset = j - row.start;
                if (offset < 0 || offset >= row.values.length) continue;
                if (candidate == null) {
                    candidateIndex.put(inputs.get(j), j);
                    candidate = searchVector(inputs.get(j));
                }
                var query = queries.get(i);
                row.values[offset] = ExactCosine.cosine(query.values, candidate.values, query.norm, candidate.norm);
            }
        }
    }

    BigDecimal similarity(StorySnapshotRepository.SnapshotInput input,
                          StorySnapshotRepository.SnapshotInput member) {
        Scores scores = scoresById.get(input.articleInputId());
        if (scores == null) return ExactCosine.similarity(vector(input), vector(member));
        // Coherence only asks for members inside this input's inclusive window.
        return ExactCosine.quantize(scores.values[candidateIndex.get(member) - scores.start]);
    }

    StorySnapshotRepository.SnapshotInput findMatch(
            StorySnapshotRepository.SnapshotInput input,
            Predicate<StorySnapshotRepository.SnapshotInput> canJoin
    ) {
        Instant first = input.effectiveAt().minus(window);
        Instant last = input.effectiveAt().plus(window);
        Scores prepared = scoresById.get(input.articleInputId());
        Vector inputVector = prepared == null ? searchVector(input) : null;
        Match strongestPositive = null;
        Match bestAssignment = null;
        Match nearestRejected = null;
        var candidates = new StorySnapshotRepository.SnapshotInput[4];
        float[][] candidateVectors = new float[4][];
        double[] norms = new double[4];
        double[] scores = new double[4];
        int index = lowerBound(first);
        while (index < inputs.size()) {
            int count = 0;
            while (count < candidates.length && index < inputs.size()) {
                var candidate = inputs.get(index++);
                if (candidate.effectiveAt().isAfter(last)) {
                    index = inputs.size();
                    break;
                }
                if (candidate.articleInputId() == input.articleInputId()) continue;
                candidates[count] = candidate;
                if (prepared != null) {
                    scores[count++] = prepared.values[index - 1 - prepared.start];
                } else {
                    Vector other = searchVector(candidate);
                    candidateVectors[count] = other.values();
                    norms[count++] = other.norm();
                }
            }
            if (prepared == null) ExactCosine.cosines(inputVector.values(), candidateVectors, inputVector.norm(), norms, scores, count);
            for (int batchIndex = 0; batchIndex < count; batchIndex++) {
                var candidate = candidates[batchIndex];
                double score = scores[batchIndex];
                comparedPairs++;
                long rounded = ExactCosine.micros(score);
                if (rounded >= threshold) {
                    boolean strongest = better(candidate, rounded, strongestPositive);
                    boolean best = better(candidate, rounded, bestAssignment) && canJoin.test(candidate);
                    if (strongest || best) {
                        var match = new Match(candidate, score, rounded);
                        if (strongest) strongestPositive = match;
                        if (best) bestAssignment = match;
                    }
                } else if (strongestPositive == null && (nearestRejected == null
                        || Double.compare(score, nearestRejected.score()) > 0
                        || (Double.compare(score, nearestRejected.score()) == 0
                        && candidate.articleRef().compareTo(nearestRejected.input().articleRef()) < 0))) {
                    nearestRejected = new Match(candidate, score, rounded);
                }
            }
        }
        if (strongestPositive != null) {
            evidence.add(decision(input, strongestPositive, false));
            if (bestAssignment != null && bestAssignment != strongestPositive) {
                evidence.add(decision(input, bestAssignment, false));
            }
        } else if (nearestRejected != null) {
            evidence.add(decision(input, nearestRejected, true));
        }
        return bestAssignment == null ? null : bestAssignment.input();
    }

    StorySnapshotService.PairSearchResult result() {
        return StorySnapshotService.rankDecisions(new ArrayList<>(evidence), comparedPairs, comparedPairs);
    }

    private int lowerBound(Instant effectiveAt) {
        int low = 0;
        int high = inputs.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (inputs.get(middle).effectiveAt().isBefore(effectiveAt)) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    private static boolean better(StorySnapshotRepository.SnapshotInput input,
                                  long score, Match current) {
        if (current == null) return true;
        int order = Long.compare(score, current.roundedScore());
        return order > 0 || (order == 0 && input.articleRef().compareTo(current.input().articleRef()) < 0);
    }

    private StorySnapshotService.PairDecision decision(
            StorySnapshotRepository.SnapshotInput input, Match match, boolean uncertain
    ) {
        var left = input.articleRef().compareTo(match.input().articleRef()) < 0 ? input : match.input();
        var right = left == input ? match.input() : input;
        BigDecimal similarity = uncertain ? ExactCosine.quantize(match.score())
                : BigDecimal.valueOf(match.roundedScore(), 6);
        return new StorySnapshotService.PairDecision(left, right, similarity,
                Duration.between(left.effectiveAt(), right.effectiveAt()).abs().toSeconds(),
                0, uncertain ? "UNCERTAIN" : "SAME_STORY",
                uncertain ? "top-one-below-threshold-v1" : version.pairRuleVersion(), uncertain);
    }

    private record Match(StorySnapshotRepository.SnapshotInput input, double score, long roundedScore) { }

    private record Vector(float[] values, double norm) { }
}
