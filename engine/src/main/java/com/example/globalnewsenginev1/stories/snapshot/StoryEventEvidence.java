package com.example.globalnewsenginev1.stories.snapshot;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class StoryEventEvidence {
    private static final int MAX_TOKENS = 64;
    private static final int MAX_TITLE_LENGTH = 512;
    private static final int MIN_SHARED_TOKENS = 6;
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Set<String> ROLES = Set.of(
            "against", "around", "at", "by", "from", "for", "in", "into", "near", "on", "to",
            "under", "versus", "vs", "with");
    private static final Set<String> CONNECTORS = Set.of(
            "and", "or", "both", "either", "several", "some", "multiple", "unknown", "other",
            "another", "affected", "various", "certain");
    private static final Set<String> LEGAL_DESIGNATIONS = Set.of(
            "inc", "incorporated", "corp", "corporation", "llc", "ltd", "limited", "plc");
    private static final Set<String> HONORIFICS = Set.of(
            "president", "senator", "governor", "chancellor", "prime", "minister");
    private static final Set<String> GENERIC_WORDS = Set.of(
            "a", "an", "the", "of", "de", "van", "inc", "incorporated", "corp", "corporation",
            "company", "co", "llc", "ltd", "limited", "plc", "firm", "group", "issuer",
            "citizen", "citizens", "customer", "customers", "residents", "resident", "investors",
            "investor", "shareholders", "shareholder", "offices", "office", "state", "states",
            "county", "counties", "region", "regions", "city", "cities", "north", "south",
            "east", "west", "northern", "southern", "eastern", "western", "central", "local",
            "regional", "national", "federal");
    private static final List<String> DEMONYM_SUFFIXES = List.of("ians", "ian", "ans", "an");

    private StoryEventEvidence() {
    }

    static boolean compatible(String leftTitle, String rightTitle) {
        if (leftTitle == null || rightTitle == null) return true;
        leftTitle = mainHeadline(leftTitle);
        rightTitle = mainHeadline(rightTitle);
        if (leftTitle.equalsIgnoreCase(rightTitle)) return true;
        if (leftTitle.length() > MAX_TITLE_LENGTH || rightTitle.length() > MAX_TITLE_LENGTH) return true;
        // Canonical order keeps ambiguous alignment ties identical in every partition path.
        boolean inOrder = leftTitle.compareTo(rightTitle) <= 0;
        List<Word> left = words(inOrder ? leftTitle : rightTitle);
        List<Word> right = words(inOrder ? rightTitle : leftTitle);
        int longer = Math.max(left.size(), right.size());
        int shorter = Math.min(left.size(), right.size());
        if (longer > MAX_TOKENS || shorter < MIN_SHARED_TOKENS || shorter * 5 < longer * 3) return true;

        int columns = right.size() + 1;
        byte[] shared = commonWords(left, right, columns);
        // Require six matched words and at least 60% of the longer title before trusting slot alignment.
        int matched = shared[0];
        if (matched < MIN_SHARED_TOKENS || matched * 5 < longer * 3) return true;

        boolean leftNameCasing = hasNameCasing(left);
        boolean rightNameCasing = hasNameCasing(right);
        int leftIndex = 0;
        int rightIndex = 0;
        int previousLeft = -1;
        int previousRight = -1;
        while (leftIndex < left.size() && rightIndex < right.size()) {
            if (left.get(leftIndex).text().equals(right.get(rightIndex).text())) {
                // A shared suffix still identifies the preceding slot as a legal name.
                int legalSuffixTokens = LEGAL_DESIGNATIONS.contains(left.get(leftIndex).text()) ? 1 : 0;
                List<Word> leftSlot = left.subList(previousLeft + 1, leftIndex + legalSuffixTokens);
                List<Word> rightSlot = right.subList(previousRight + 1, rightIndex + legalSuffixTokens);
                // A title replacing a given name before a shared surname does not contradict identity.
                boolean honorificVariation = left.get(leftIndex).capitalized() && right.get(rightIndex).capitalized()
                        && !GENERIC_WORDS.contains(left.get(leftIndex).text())
                        && !ROLES.contains(left.get(leftIndex).text()) && !CONNECTORS.contains(left.get(leftIndex).text())
                        && !continuesLegalName(left, leftIndex) && !continuesLegalName(right, rightIndex)
                        && (honorific(leftSlot) != honorific(rightSlot));
                // Only a substitution bounded by shared words on both sides establishes comparable roles.
                if (previousLeft >= 0 && previousRight >= 0
                        && !honorificVariation && conflicts(leftSlot, leftNameCasing, rightSlot, rightNameCasing)) {
                    return false;
                }
                previousLeft = leftIndex++;
                previousRight = rightIndex++;
            } else if (shared[(leftIndex + 1) * columns + rightIndex] > shared[leftIndex * columns + rightIndex + 1]) {
                leftIndex++;
            } else {
                rightIndex++;
            }
        }
        return true;
    }

    private static boolean honorific(List<Word> slot) {
        return !slot.isEmpty() && slot.stream().allMatch(word -> HONORIFICS.contains(word.text()));
    }

    private static boolean continuesLegalName(List<Word> title, int from) {
        for (int i = from; i < title.size(); i++) {
            Word word = title.get(i);
            if (LEGAL_DESIGNATIONS.contains(word.text())) return true;
            if (!word.capitalized() && !GENERIC_WORDS.contains(word.text())) return false;
        }
        return false;
    }

    private static String mainHeadline(String title) {
        // Pipe-separated suffixes can carry publisher names or feed labels.
        int boundary = title.indexOf('|');
        return boundary < 0 ? title : title.substring(0, boundary).stripTrailing();
    }

    private static byte[] commonWords(List<Word> left, List<Word> right, int columns) {
        // Either title has at most 64 words, so every length fits in a byte.
        byte[] lengths = new byte[(left.size() + 1) * columns];
        for (int i = left.size() - 1; i >= 0; i--) {
            for (int j = right.size() - 1; j >= 0; j--) {
                int index = i * columns + j;
                lengths[index] = left.get(i).text().equals(right.get(j).text())
                        ? (byte) (1 + lengths[index + columns + 1])
                        : (byte) Math.max(lengths[index + columns], lengths[index + 1]);
            }
        }
        return lengths;
    }

    private static boolean conflicts(List<Word> left, boolean leftNameCasing,
                                     List<Word> right, boolean rightNameCasing) {
        List<String> leftName = name(left, leftNameCasing);
        List<String> rightName = name(right, rightNameCasing);
        if (leftName.isEmpty() || rightName.isEmpty()
                || String.join("", leftName).equals(String.join("", rightName))) return false;
        // Shared terms, inflections and initials leave identity unresolved rather than contradicting it.
        return leftName.stream().noneMatch(a -> rightName.stream().anyMatch(b -> aliases(a, b)))
                && !initialsMatch(leftName, rightName) && !initialsMatch(rightName, leftName);
    }

    private static boolean hasNameCasing(List<Word> title) {
        return title.stream().filter(word -> !word.capitalized() && word.text().length() >= 4
                && Character.isLetter(word.text().codePointAt(0)) && !GENERIC_WORDS.contains(word.text())
                && !ROLES.contains(word.text()) && !CONNECTORS.contains(word.text())).limit(2).count() == 2;
    }

    private static List<String> name(List<Word> slot, boolean hasNameCasing) {
        if (slot.isEmpty() || slot.size() > 6) return List.of();
        if (ROLES.contains(slot.getFirst().text()) || ROLES.contains(slot.getLast().text())) return List.of();
        // In title case, capitalized words need an independent name marker.
        if (!hasNameCasing && !LEGAL_DESIGNATIONS.contains(slot.getLast().text())) return List.of();
        List<String> result = new ArrayList<>();
        boolean hasAbbreviation = false;
        for (Word word : slot) {
            if (CONNECTORS.contains(word.text())) return List.of();
            if (!GENERIC_WORDS.contains(word.text())) {
                if (!word.capitalized()) return List.of();
                result.add(word.text());
                hasAbbreviation |= word.abbreviation();
            }
        }
        if (result.size() == 1 && hasAbbreviation) return List.of();
        return result.stream().anyMatch(word -> word.length() >= 4) ? result : List.of();
    }

    private static boolean aliases(String left, String right) {
        return left.equals(right)
                || (left.length() >= 3 && (left + "s").equals(right))
                || (right.length() >= 3 && (right + "s").equals(left))
                || demonymOf(left, right) || demonymOf(right, left)
                || oneEditApart(left, right);
    }

    private static boolean oneEditApart(String left, String right) {
        String shorter = left.length() <= right.length() ? left : right;
        String longer = left.length() <= right.length() ? right : left;
        if (shorter.length() < 6 || longer.length() - shorter.length() > 1) return false;

        int firstDifference = 0;
        while (firstDifference < shorter.length()
                && shorter.charAt(firstDifference) == longer.charAt(firstDifference)) {
            firstDifference++;
        }
        if (firstDifference == shorter.length()) return true;
        int shorterSuffix = firstDifference + (shorter.length() == longer.length() ? 1 : 0);
        return longer.regionMatches(firstDifference + 1, shorter, shorterSuffix,
                shorter.length() - shorterSuffix);
    }

    private static boolean demonymOf(String word, String base) {
        for (String suffix : DEMONYM_SUFFIXES) {
            int stemLength = word.length() - suffix.length();
            if (stemLength >= 3 && word.endsWith(suffix)
                    && base.length() >= stemLength && base.length() <= stemLength + 2
                    && base.startsWith(word.substring(0, stemLength))) return true;
        }
        return false;
    }

    private static boolean initialsMatch(List<String> shortName, List<String> words) {
        int initialCount = 0;
        while (initialCount < shortName.size() && shortName.get(initialCount).length() == 1) initialCount++;
        if (initialCount < 2 || initialCount > words.size()) return false;
        for (int i = 0; i < initialCount; i++) {
            if (!words.get(i).startsWith(shortName.get(i))) return false;
        }
        return true;
    }

    private static List<Word> words(String title) {
        String normalized = MARKS.matcher(Normalizer.normalize(title, Normalizer.Form.NFKD)).replaceAll("");
        var matcher = TOKEN.matcher(normalized);
        List<Word> words = new ArrayList<>();
        while (matcher.find() && words.size() <= MAX_TOKENS) {
            String token = matcher.group();
            boolean capitalized = Character.isUpperCase(token.codePointAt(0));
            boolean abbreviation = capitalized && token.equals(token.toUpperCase(Locale.ROOT));
            words.add(new Word(token.toLowerCase(Locale.ROOT), capitalized, abbreviation));
        }
        return words;
    }

    private record Word(String text, boolean capitalized, boolean abbreviation) { }
}
