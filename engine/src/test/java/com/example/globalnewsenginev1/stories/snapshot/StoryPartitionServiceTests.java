package com.example.globalnewsenginev1.stories.snapshot;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoryPartitionServiceTests {
    private static final Instant START = Instant.parse("2026-07-25T00:00:00Z");

    @Test
    void partitionsEmptyInputsAndIsolatedArticlesWithoutLosingMembers() {
        assertThat(partition(List.of()).components()).isEmpty();
        var result = partition(List.of(input("c", 49, 1, 0), input("b", 0, 0, 1),
                input("a", 0, 1, 0)));
        assertThat(groups(result)).containsExactly(List.of("a"), List.of("b"), List.of("c"));
        assertThat(result.decisions()).isEmpty();
        assertThat(result.components()).allSatisfy(component -> {
            assertThat(component.medoidArticleRef()).isEqualTo(component.members().getFirst().articleRef());
            assertThat(component.members().getFirst().similarityToMedoid()).isEqualByComparingTo("1");
        });
    }

    @Test
    void choosesHighestMeanMedoidAndUsesTimeThenReferenceForTies() {
        var result = partition(List.of(angle("a", 0, 0), angle("b", 0, 20), angle("c", 0, 40)));
        assertThat(groups(result)).containsExactly(List.of("a", "b", "c"));
        assertThat(result.components().getFirst().medoidArticleRef()).isEqualTo("b");
        var ties = partition(List.of(angle("a", 1, 0), angle("z", 0, 0), angle("b", 0, 0)));
        assertThat(ties.components().getFirst().medoidArticleRef()).isEqualTo("b");
        // Merge priority uses articleRef, independently of the medoid's effectiveAt tie-break.
        assertThat(ties.decisions().getFirst().leftArticleRefs()).containsExactly("a");
        assertThat(ties.decisions().getFirst().rightArticleRefs()).containsExactly("b");
    }

    @Test
    void appliesQuantizedSimilarityAndInclusiveVersionedTimeBoundaries() {
        for (int hours : List.of(24, 48, 72)) {
            var boundary = input("b", hours, 0.6999998f, (float) Math.sqrt(1 - 0.6999998 * 0.6999998));
            var inside = StoryPartitionService.partition(rules(hours), List.of(input("a", 0, 1, 0), boundary));
            assertThat(inside.components()).hasSize(1);
            assertThat(inside.decisions().getFirst().medoidSimilarity()).isEqualByComparingTo("0.700000");
            var late = new StorySnapshotRepository.SnapshotInput(boundary.articleInputId(), "b",
                    boundary.articleInputFingerprint(), boundary.effectiveAt().plusNanos(1000),
                    "PUBLISHED_AT", boundary.titleInputHash(), boundary.embeddingArtifactId(),
                    boundary.vectorHash(), boundary.vectorBytes(), 2);
            assertThat(StoryPartitionService.partition(rules(hours),
                    List.of(input("a", 0, 1, 0), late)).components()).hasSize(2);
        }
        assertThat(partition(List.of(input("a", 0, 1, 0),
                input("b", 0, 0.699999f, (float) Math.sqrt(1 - 0.699999 * 0.699999))))
                .components()).hasSize(2);
    }

    @Test
    void rejectsSingleLinkageChainAndReportsViolatingRadius() {
        var result = partition(List.of(angle("a", 0, 45), angle("b", 0, 175),
                angle("c", 0, 80), angle("d", 0, 105), angle("e", 0, 30), angle("f", 0, 10)));
        assertThat(groups(result)).containsExactly(List.of("a", "e", "f"), List.of("b"), List.of("c", "d"));
        var rejected = result.decisions().stream().filter(d -> !d.accepted()).toList();
        assertThat(rejected).hasSize(1);
        assertThat(rejected.getFirst().members()).anySatisfy(member ->
                assertThat(member.similarityToMedoid()).isLessThan(new BigDecimal("0.700000")));
        assertThat(result.components()).allSatisfy(component ->
                assertThat(component.members()).allSatisfy(member ->
                        assertThat(member.similarityToMedoid()).isGreaterThanOrEqualTo(new BigDecimal("0.7"))));
    }

    @Test
    void retriesRejectedUnionWhenAnotherMergeChangesItsMedoid() {
        var inputs = List.of(angle("a", 42, 100), angle("b", 48, 55), angle("c", 12, 15),
                angle("d", 6, 55), angle("e", 24, 75), angle("f", 30, 10));
        var result = partition(inputs);
        assertThat(groups(result)).containsExactly(List.of("d", "e", "a", "b"), List.of("c", "f"));
        var rejected = result.decisions().stream().filter(d -> !d.accepted()).findFirst().orElseThrow();
        assertThat(rejected.proposedMedoidArticleRef()).isEqualTo("d");
        assertThat(rejected.members()).anySatisfy(member ->
                assertThat(member.timeDistance()).isGreaterThan(Duration.ofHours(24)));
        var last = result.decisions().getLast();
        assertThat(last.accepted()).isTrue();
        assertThat(last.proposedMedoidArticleRef()).isEqualTo("e");
        assertThat(last.members()).extracting(StoryPartitionService.MemberEvidence::articleRef)
                .containsExactly("d", "e", "a", "b");
        for (int seed = 0; seed < 30; seed++) {
            var shuffled = new ArrayList<>(inputs);
            Collections.shuffle(shuffled, new Random(seed));
            assertThat(partition(shuffled)).isEqualTo(result);
        }
    }

    @Test
    void incrementalAssignmentRequiresCoherenceWithEveryExistingStoryMember() {
        var existingA = titledAngle("a", 0, "Alpha event");
        var existingB = titledAngle("b", 40, "Alpha event follow-up");
        var changed = titledAngle("c", -40, "Different event");
        UUID storyId = UUID.randomUUID();
        var inputs = List.of(existingA, existingB, changed);

        var result = StoryPartitionService.incrementalPartition(coherentRules(),
                inputs, incrementalSearch(inputs), Set.of("c"), List.of(
                        new StorySnapshotRepository.ExistingAssignment("a", storyId, "a"),
                        new StorySnapshotRepository.ExistingAssignment("b", storyId, "a")));

        assertThat(groups(result)).containsExactly(List.of("c"));
    }

    @Test
    void incrementalAssignmentTriesTheNextCompatibleStory() {
        var firstNear = titledAngle("a", 5, "Alpha event");
        var firstFar = titledAngle("b", 60, "Alpha event");
        var second = titledAngle("d", 20, "Alpha event");
        var changed = titledAngle("c", 0, "Alpha event");
        UUID firstStory = UUID.randomUUID();
        UUID secondStory = UUID.randomUUID();
        var inputs = List.of(firstNear, firstFar, second, changed);

        var result = StoryPartitionService.incrementalPartition(coherentRules(),
                inputs, incrementalSearch(inputs), Set.of("c"), List.of(
                        new StorySnapshotRepository.ExistingAssignment("a", firstStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("b", firstStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("d", secondStory, "d")));

        assertThat(groups(result)).containsExactly(List.of("d", "c"));
    }

    @Test
    void incrementalNoOpOmitsAllExistingGroups() {
        var inputs = List.of(titledAngle("a", 0, "Alpha event"),
                titledAngle("b", 20, "Alpha event"), titledAngle("c", 90, "Other event"));
        UUID firstStory = UUID.randomUUID();
        UUID secondStory = UUID.randomUUID();

        var result = StoryPartitionService.incrementalPartition(coherentRules(),
                inputs, incrementalSearch(inputs), Set.of(), List.of(
                        new StorySnapshotRepository.ExistingAssignment("a", firstStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("b", firstStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("c", secondStory, "c")));

        assertThat(result.components()).isEmpty();
        assertThat(result.decisions()).isEmpty();
    }

    @Test
    void incrementalMoveRebuildsTheSourceAndSelectedTargetButOmitsUnrelatedGroups() {
        var inputs = List.of(titledAngle("a", 90, "Changed event"),
                titledAngle("b", 0, "Original event"), titledAngle("c", 90, "Changed event"),
                titledAngle("d", 180, "Unrelated event"));
        UUID sourceStory = UUID.randomUUID();
        UUID targetStory = UUID.randomUUID();
        UUID unrelatedStory = UUID.randomUUID();

        var result = StoryPartitionService.incrementalPartition(coherentRules(),
                inputs, incrementalSearch(inputs), Set.of("a"), List.of(
                        new StorySnapshotRepository.ExistingAssignment("a", sourceStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("b", sourceStory, "a"),
                        new StorySnapshotRepository.ExistingAssignment("c", targetStory, "c"),
                        new StorySnapshotRepository.ExistingAssignment("d", unrelatedStory, "d")));

        assertThat(groups(result)).containsExactlyInAnyOrder(List.of("a", "c"), List.of("b"));
        assertThat(result.components()).extracting(StoryPartitionService.Component::medoidArticleRef)
                .containsExactlyInAnyOrder("b", "c");
    }

    private static StoryIncrementalPairSearch incrementalSearch(
            List<StorySnapshotRepository.SnapshotInput> inputs
    ) {
        var version = new StorySnapshotRepository.ClusteringVersion(1, "version", 2, 24,
                new BigDecimal("0.700000"), "exact-cosine-radius-v1", "pair-rule");
        return new StoryIncrementalPairSearch(version, inputs);
    }

    @Test
    void eventEvidenceSeparatesExplicitLegalNamesAndAbstainsOnTitleCase() {
        String glass = investorNotice("O-I Glass, Inc.", "15.01");
        String coastal = investorNotice("Coastal Financial Corporation", "43.52");
        String rhodeIsland = officeAlert("Rhode Islanders");
        String massachusetts = officeAlert("Massachusetts Customers");

        assertEventEvidencePartition(glass, coastal, 0.722021, false);
        assertEventEvidencePartition(rhodeIsland, massachusetts, 0.879956, true);
        assertEventEvidencePartition(
                "Council Confirms Revised Dates for Spring Festival This Year",
                "Council Confirms Updated Dates for Spring Festival This Year", 0.85, true);
        assertEventEvidencePartition(massachusetts, officeAlert("Texans") + ", Promotes Online Services",
                0.73566, true);
    }

    @Test
    void eventEvidenceSeparatesExplicitIssuersWithTheSameLegalSuffix() {
        assertEventEvidencePartition(investorNotice("Apple Inc", "15.01"),
                investorNotice("Tesla Inc", "15.01"), 0.85, false);
        assertEventEvidencePartition(investorNotice("Apple Corporation", "15.01"),
                investorNotice("Tesla Corporation", "15.01"), 0.85, false);
    }

    @Test
    void eventEvidenceKeepsSameIssuerSuffixAndAliasVariants() {
        assertEventEvidencePartition(investorNotice("Apple Inc", "15.01"),
                investorNotice("Apple Incorporated", "15.01"), 0.85, true);
        assertEventEvidencePartition(investorNotice("O-I Glass Inc", "15.01"),
                investorNotice("OI Glass Inc", "15.01"), 0.85, true);
    }

    @Test
    void eventEvidenceKeepsHonorificNameVariantsWithSharedNameContext() {
        assertEventEvidencePartition(
                "Officials meet Donald Trump after two days of trade talks",
                "Officials meet President Trump after two days of trade talks", 0.85, true);
        assertEventEvidencePartition(
                "Officials meet Friedrich Merz after two days of trade talks",
                "Officials meet Chancellor Merz after two days of trade talks", 0.85, true);
    }

    @Test
    void eventEvidenceStillSeparatesDistinctNamesWithSharedOrdinaryContext() {
        assertEventEvidencePartition(
                "Officials meet Donald Trump after two days of trade talks",
                "Officials meet Joe Biden after two days of trade talks", 0.85, false);
        assertEventEvidencePartition(
                "Officials meet President Trump after two days of trade talks",
                "Officials meet Donald Biden after two days of trade talks", 0.85, false);
        assertEventEvidencePartition(
                "Investor notice for Apple Holdings Inc before the next deadline",
                "Investor notice for Tesla Holdings Inc before the next deadline", 0.85, false);
        assertEventEvidencePartition(
                "Officials announce the Lantern Festival after two days of talks",
                "Officials announce the River Festival after two days of talks", 0.85, false);
    }

    @Test
    void eventEvidenceDoesNotTreatIssuerNameWordsAsHonorifics() {
        assertEventEvidencePartition(
                "Investor notice for Prime Holdings Inc before the next deadline",
                "Investor notice for Tesla Holdings Inc before the next deadline", 0.85, false);
        assertEventEvidencePartition(
                "Investor notice for Prime Global Holdings Inc before the next deadline",
                "Investor notice for Tesla Global Holdings Inc before the next deadline", 0.85, false);
        assertEventEvidencePartition(
                "Investor notice for Prime Bank of America Inc before the next deadline",
                "Investor notice for Tesla Bank of America Inc before the next deadline", 0.85, false);
    }

    @Test
    void eventEvidenceKeepsAliasesAndAbstainsOnMissingOrMultipleTargets() {
        String glass = investorNotice("O-I Glass, Inc.", "15.01");
        String coastal = investorNotice("Coastal Financial Corporation", "43.52");
        String rhodeIsland = officeAlert("Rhode Islanders");

        assertEventEvidencePartition(glass, "OI Glass investors: securities fraud class-action deadline", 0.85, true);
        assertEventEvidencePartition(coastal, "COFS investors: securities fraud class action deadline", 0.85, true);
        assertEventEvidencePartition(glass,
                "Investors advised of securities fraud class action deadline following stock drop", 0.85, true);
        assertEventEvidencePartition(glass, "Affected investors: securities fraud class action deadline", 0.85, true);
        assertEventEvidencePartition(glass,
                "What should the issuer's investors know about the securities fraud class action?", 0.85, true);
        assertEventEvidencePartition(rhodeIsland, "SSA updates office status in R.I.", 0.85, true);
        assertEventEvidencePartition(rhodeIsland, officeAlert("Rhode Island and Massachusetts residents"), 0.85, true);
        assertEventEvidencePartition(rhodeIsland, "SSA updates office status for several locations", 0.85, true);
    }

    @Test
    void eventEvidenceSeparatesDifferentIdentitiesInComparableRolesAcrossTopics() {
        assertEventEvidencePartition(
                "Court hears suit against Jordan Lee after the February contract dispute",
                "Court hears suit against Alex Chen after the February contract dispute", 0.85, false);
        assertEventEvidencePartition(
                "Train service resumes in Galway after flooding closes town station",
                "Train service resumes in Cork after flooding closes town station", 0.85, false);
        assertEventEvidencePartition(
                "Watch the Lantern Festival and parade from the city hall square",
                "Watch the River Concert and parade from the city hall square", 0.85, false);
    }

    @Test
    void eventEvidenceAbstainsWithoutAComparableRoleOrAnExplicitIdentity() {
        assertEventEvidencePartition(
                "Court hears suit against Jordan Lee after the February contract dispute",
                "Court hears suit filed by Alex Chen after the February contract dispute", 0.85, true);
        assertEventEvidencePartition(
                "The February dispute returns to court as judges hear Jordan Lee's case",
                "Court hears suit against Jordan Lee after the February contract dispute", 0.85, true);
        assertEventEvidencePartition(
                "Train service resumes in Galway after flooding closes town station",
                "Train service resumes in the region after flooding closes town station", 0.85, true);
        assertEventEvidencePartition(
                "Rescuers find 15 people after flooding closes the downtown train station",
                "Rescuers find 16 people after flooding closes the downtown train station", 0.85, true);
    }

    @Test
    void eventEvidenceAbstainsOnAnAbbreviationAndItsFullName() {
        assertEventEvidencePartition(
                "Officials announce agreement with NATO after two days of talks",
                "Officials announce agreement with North Atlantic Treaty Organization after two days of talks",
                0.85, true);
    }

    @Test
    void eventEvidenceIgnoresPublisherLabelsButStillComparesMainHeadlines() {
        assertEventEvidencePartition(
                "Council approves extra funding after the floods | The Bristol Observer",
                "Council approves extra funding after the floods | The Exeter Observer", 0.85, true);
        assertEventEvidencePartition(
                "Train service resumes in Galway after flooding closes town station | The Bristol Observer",
                "Train service resumes in Cork after flooding closes town station | The Exeter Observer",
                0.85, false);
    }

    @Test
    void eventEvidenceAbstainsOnSingleEditNameVariantsAcrossTopics() {
        assertEventEvidencePartition(
                "Inspectors review an incident involving Amtrak after the station evacuation",
                "Inspectors review an incident involving Amtrack after the station evacuation",
                0.85, true);
        assertEventEvidencePartition(
                "Council hears from Morgan Stone after the flood review this week",
                "Council hears from Morgen Stone after the flood review this week", 0.85, true);
    }

    @Test
    void ambiguousTitleCannotBridgeConflictingIdentitiesInAComponent() {
        var inputs = List.of(
                titledAngle("a", 0, "Agency warns Jordan Lee to prepare for the power outage this week"),
                titledAngle("b", 0, "Agency warns customers to prepare for the power outage this week"),
                titledAngle("c", 0, "Agency warns Alex Chen to prepare for the power outage this week"));

        var result = StoryPartitionService.partition(eventEvidenceRules(), inputs);

        assertThat(groups(result)).hasSize(2).noneMatch(group -> group.containsAll(List.of("a", "c")));
    }

    @Test
    void rejectsUnsupportedRulesDuplicateArticlesAndInvalidArtifacts() {
        var valid = input("a", 0, 1, 0);
        assertThatThrownBy(() -> partition(List.of(valid, valid)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> StoryPartitionService.partition(rules(25), List.of(valid)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported");
        var unsupported = new StoryPartitionService.SnapshotRules(1, "s", "h", "v", 2, 24,
                new BigDecimal("0.7"), "exact-cosine-radius-v1", "unknown-rule");
        assertThatThrownBy(() -> StoryPartitionService.partition(unsupported, List.of(valid)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> partition(List.of(input("a", 0, 0, 0))))
                .isInstanceOf(ExactCosine.InvalidVectorException.class);
        var wrongDimension = new StorySnapshotRepository.SnapshotInput(1, "a", "fp", START,
                "PUBLISHED_AT", "title", 1, valid.vectorHash(), valid.vectorBytes(), 3);
        assertThatThrownBy(() -> partition(List.of(wrongDimension)))
                .isInstanceOfSatisfying(ExactCosine.InvalidVectorException.class,
                        e -> assertThat(e.code()).isEqualTo("DIMENSION_MISMATCH"));
        valid.vectorBytes()[0] ^= 1;
        assertThatThrownBy(() -> partition(List.of(valid)))
                .isInstanceOfSatisfying(ExactCosine.InvalidVectorException.class,
                        e -> assertThat(e.code()).isEqualTo("VECTOR_HASH"));
    }

    private static StoryPartitionService.Partition partition(List<StorySnapshotRepository.SnapshotInput> inputs) {
        var diagnostic = StoryPartitionService.partition(rules(24), inputs);
        var publication = StoryPartitionService.partition(rules(24), inputs, false);
        assertThat(publication.components()).isEqualTo(diagnostic.components());
        assertThat(publication.decisions()).isEmpty();
        var sorted = inputs.stream().sorted(java.util.Comparator
                .comparing(StorySnapshotRepository.SnapshotInput::effectiveAt)
                .thenComparing(StorySnapshotRepository.SnapshotInput::articleRef)).toList();
        var version = new StorySnapshotRepository.ClusteringVersion(1, "version", 2, 24,
                new BigDecimal("0.700000"), "exact-cosine-radius-v1", "pair-rule");
        var pairs = StorySnapshotService.search(version, sorted);
        assertThat(StoryPartitionService.partitionForPublication(rules(24), sorted, pairs.decisions()).components())
                .isEqualTo(diagnostic.components());
        return diagnostic;
    }

    private static StoryPartitionService.SnapshotRules rules(int window) {
        return new StoryPartitionService.SnapshotRules(1, "snapshot", "input-hash", "version", 2,
                window, new BigDecimal("0.700000"), "exact-cosine-radius-v1", StoryPartitionService.COMPONENT_RULE);
    }

    private static StoryPartitionService.SnapshotRules coherentRules() {
        return new StoryPartitionService.SnapshotRules(1, "snapshot", "input-hash", "version", 2,
                24, new BigDecimal("0.700000"), "exact-cosine-radius-v1",
                StoryPartitionService.COHERENT_COMPONENT_RULE);
    }

    private static StoryPartitionService.SnapshotRules eventEvidenceRules() {
        return new StoryPartitionService.SnapshotRules(1, "snapshot", "input-hash", "version", 2,
                24, new BigDecimal("0.700000"), "exact-cosine-radius-v1",
                StoryPartitionService.EVENT_EVIDENCE_COMPONENT_RULE);
    }

    private static void assertEventEvidencePartition(String leftTitle, String rightTitle, double similarity, boolean merges) {
        assertThat(StoryEventEvidence.compatible(rightTitle, leftTitle))
                .isEqualTo(StoryEventEvidence.compatible(leftTitle, rightTitle));
        var left = titledAngle("a", 0, leftTitle);
        var right = titledAngle("b", Math.toDegrees(Math.acos(similarity)), rightTitle);
        var inputs = List.of(left, right);
        var pair = new StorySnapshotService.PairDecision(left, right, BigDecimal.valueOf(similarity),
                0, 1, "SAME_STORY", "pair-rule", false);
        List<List<String>> expected = merges ? List.of(List.of("a", "b")) : List.of(List.of("a"), List.of("b"));

        assertThat(groups(StoryPartitionService.partition(coherentRules(), inputs)))
                .containsExactly(List.of("a", "b"));
        assertThat(groups(StoryPartitionService.partition(eventEvidenceRules(), inputs))).isEqualTo(expected);
        assertThat(groups(StoryPartitionService.partitionForPublication(eventEvidenceRules(), inputs, List.of(pair))))
                .isEqualTo(expected);
        assertThat(groups(StoryPartitionService.incrementalPartition(eventEvidenceRules(), inputs, incrementalSearch(inputs),
                Set.of("b"), List.of(new StorySnapshotRepository.ExistingAssignment("a", UUID.randomUUID(), "a")))))
                .isEqualTo(merges ? expected : List.of(List.of("b")));
    }

    private static String investorNotice(String issuer, String percentage) {
        return "What Should " + issuer + " Investors Know After " + percentage
                + "% Stock Drop? The Law Offices of Frank R. Cruz Outlines Securities Fraud Class Action"
                + " Lead Plaintiff Deadline";
    }

    private static String officeAlert(String audience) {
        return "Social Security Administration Alerts " + audience + " to Changed Office Status";
    }

    private static List<List<String>> groups(StoryPartitionService.Partition result) {
        return result.components().stream().map(component -> component.members().stream()
                .map(StoryPartitionService.MemberEvidence::articleRef).toList()).toList();
    }

    private static StorySnapshotRepository.SnapshotInput angle(String ref, long hours, double degrees) {
        return input(ref, hours, (float) Math.cos(Math.toRadians(degrees)),
                (float) Math.sin(Math.toRadians(degrees)));
    }

    private static StorySnapshotRepository.SnapshotInput titledAngle(
            String ref, double degrees, String title) {
        byte[] bytes = ByteBuffer.allocate(8)
                .putFloat((float) Math.cos(Math.toRadians(degrees)))
                .putFloat((float) Math.sin(Math.toRadians(degrees))).array();
        return new StorySnapshotRepository.SnapshotInput(ref.charAt(0), ref, "fingerprint-" + ref,
                START, "PUBLISHED_AT", title, "title-" + ref, ref.charAt(0),
                StorySnapshotCanonicalizer.sha256(bytes), bytes, 2);
    }

    private static StorySnapshotRepository.SnapshotInput input(String ref, long hours, float x, float y) {
        byte[] bytes = ByteBuffer.allocate(8).putFloat(x).putFloat(y).array();
        return new StorySnapshotRepository.SnapshotInput(ref.charAt(0), ref, "fingerprint-" + ref,
                START.plus(Duration.ofHours(hours)), "PUBLISHED_AT", "title-" + ref, ref.charAt(0),
                StorySnapshotCanonicalizer.sha256(bytes), bytes, 2);
    }
}
