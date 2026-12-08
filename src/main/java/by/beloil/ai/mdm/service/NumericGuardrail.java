package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.UnitNormalizationResult.UnitGroup;
import com.google.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;
import org.apache.commons.text.similarity.CosineSimilarity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Post-processing guardrail that validates and splits AI-generated {@link UnitGroup} clusters.
 * <p>
 * Ensures that unit variants with differing scale multipliers ({@code тыс}, {@code млн}),
 * numeric quantities, measurement dimensions ({@code мл} vs. {@code г}, {@code м3} vs. {@code шт}),
 * or packaging/container types ({@code канистра} vs. {@code бочка}) are never merged together,
 * and verifies that the LLM-proposed canonical name preserves the exact signature.
 */
@Slf4j
public class NumericGuardrail {

    // ==================== CONSTANTS ====================

    // --- 1. Scale Multipliers ---
    /*
     * Maps Russian scale prefixes/stems (covering abbreviations and
     * inflected words like "тысяч", "миллионов") to canonical multipliers.
     */
    private static final Map<String, String> SCALE_PREFIX_MAP = Map.of(
            "тыс",      "тыс",
            "млн",      "млн",
            "миллион",  "млн",
            "млрд",     "млрд",
            "миллиард", "млрд"
    );

    // --- 2. Fuzzy Matching ---
    /*
     * Fuzzy string matching algorithms for typo detection:
     * - JARO_WINKLER: prefix-weighted similarity score (0.0 to 1.0), best for matching word roots/starts
     * - LEVENSHTEIN: minimum single-character edit distance, best for catching typos anywhere in short tokens
     */
    private static final JaroWinklerSimilarity JARO_WINKLER = new JaroWinklerSimilarity();
    private static final LevenshteinDistance LEVENSHTEIN = LevenshteinDistance.getDefaultInstance();

    // --- 3. Stop Words ---
    /*
     * Prepositions and descriptive noise words ignored during unknown container discovery
     * (e.g., prevents extracting "вес", "без", or "жидк" from "вес без жидк 0,09 кг" as container candidates).
     */
    private static final Set<String> STOP_WORDS = Set.of(
            "без", "для", "под", "над", "при", "про", "или", "нет",
            "вес", "брутто", "нетто", "масса", "жидк"
    );

    // --- 4. Delimiters & Split Patterns ---
    /*
     * Token delimiter pattern: matches everything EXCEPT letters, digits, ², and ³
     * (superscripts are preserved so area/volume units like "м²" and "м³" stay intact).
     */
    private static final Pattern WORD_SPLIT_PATTERN = Pattern.compile("[^\\p{L}0-9³²]+");

    /*
     * Extracts "number + unit" pairs while skipping optional scale multipliers ("тыс", "млн", "млрд"):
     * - group(1): integer or decimal number (e.g., "15", "2.5", "1,5")
     * - group(2): optional simple or composite unit (e.g., "шт", "куб. м", "м куб.", "пог. м")
     *
     * Examples:
     * - "бочка 0,5 куб. м" -> group(1) = "0,5", group(2) = "куб. м"
     * - "1 тыс. шт."  -> group(1) = "1",    group(2) = "шт."
     * - "100-мм"      -> group(1) = "100",  group(2) = "мм"
     */
    private static final Pattern NUMBER_AND_UNIT_PATTERN = Pattern.compile(
            "(\\d+(?:[.,]\\d+)?)[-\\s]*(?:(?:тыс|млн|млрд)\\.?\\s*)?" + 
            "((?:(?:куб|кв|пог)\\.?\\s*)?\\p{L}[\\p{L}0-9³²]*\\.?(?:\\s*(?:куб|кв|пог)\\.?)?)?" 
    );

    // Extracts the unit of measurement when quantity equals 1:
    // "1 шт.", "1,00 м²", "1.0 литр", "1 упак. 100 г" -> group(1) = "упак. 100 г"
    private static final Pattern LONE_ONE_WITH_UNIT_PATTERN = Pattern.compile(
         "^1(?:[.,]0+)?\\s+(\\p{L}[\\p{L}0-9³²\\s.]*)$"
    );
    
    /**
     * Matches words containing mixed Cyrillic and Latin scripts:
     * - (?=[\p{L}]*[\p{IsCyrillic}]) — Positive lookahead: ensures at least one Cyrillic letter exists in the sequence.
     * - (?=[\p{L}]*[a-zA-Z])} — Positive lookahead: ensures at least one Latin letter exists in the same sequence.
     * - [\p{L}]+} — Captures the entire word consisting of any Unicode letters.
     */
    private static final Pattern MIXED_SCRIPT_WORD = Pattern.compile("(?=[\\p{L}]*[\\p{IsCyrillic}])(?=[\\p{L}]*[a-zA-Z])[\\p{L}]+");
    
    /**
     * Matches "number + attached/spaced unit" expressions inside compound strings
     * (e.g., "0,9л", "4л", "10 литров", "455 гр.", "1,5 м3").
     * Group 1 captures the numeric value; Group 2 captures the unit token (including optional trailing dot or superscript).
     */
    private static final Pattern COMPOUND_NUM_UNIT_PATTERN = Pattern.compile(
    		"(\\d+(?:[.,]\\d+)?)\\s*(\\p{L}[\\p{L}0-9³²]*\\.?)" 
    );


    // ==================== INSTANCE FIELDS ====================

    /*
     * Compiled matching rules from YAML configs and session tracker for unrecognized tokens:
     * - unitRules: "number + unit" combinations (e.g., "1 штука" or "1 шт" -> "1:шт")
     * - containerRules: container/packaging units (e.g., "комплекта" or "к-т" -> "комплект")
     * - unknownRulesCollector: collects unrecognized units and containers for YAML template export
     */
    private final List<StemRule> unitRules;
    private final List<StemRule> containerRules;
    private final UnknownRulesCollector unknownRulesCollector;
    
    private static final CosineSimilarity COSINE_SIMILARITY = new CosineSimilarity();

    /**
     * Vectorizes a word into character bigram frequency map with boundary markers.
     * Example: "пара" -> {"^п": 1, "па": 1, "ар": 1, "ра": 1, "а$": 1}
     */
    private static Map<CharSequence, Integer> toBigramVector(String word) {
        String padded = "^" + word.toLowerCase(Locale.ROOT) + "$";
        Map<CharSequence, Integer> vector = new HashMap<>();
        for (int i = 0; i < padded.length() - 1; i++) {
            String bigram = padded.substring(i, i + 2);
            // V merge(K key, V value, BiFunction<? super V, ? super V, ? extends V> remappingFunction)
            vector.merge(bigram, 1, Integer::sum);
        }
        return vector;
    }

    // ==================== CONSTRUCTORS ====================

    @Inject
    public NumericGuardrail(
            UnitRulesConfig unitConfig,
            ContainerRulesConfig containerConfig,
            UnknownRulesCollector unknownRulesCollector) {
        this.unitRules = toStemRules(unitConfig.unitRules());
        this.containerRules = toStemRules(containerConfig.containerRules());
        this.unknownRulesCollector = unknownRulesCollector;
    }

    // ==================== PUBLIC API ====================

    /**
     * Audits raw LLM unit groups, splitting mismatched variants into strict signature buckets
     * and falling back to the safest variant if the proposed canonical name distorts the signature.
     *
     * @param rawGroups raw unit groups returned by the LLM, where the model has combined strings it considers similar
     *                  (e.g., {@code new UnitGroup("канистра", List.of("канистра 5 л", "кан. 5л", "канистра 20 л", "бочка 20 л"))})
     * @return validated list of safe, consistent {@link UnitGroup} instances
     */
    public List<UnitGroup> validateAndSplit(List<UnitGroup> rawGroups) {
        /*
         * Example of splitting a mixed LLM group:
         * Input variants: ["канистра 5 л", "кан. 5л", "канистра 20 л", "бочка 20 л", "тыс. шт.", "шт."]
         * Resulting signature buckets:
         *  1. bucket :канистра:#5:л  -> ["канистра 5 л", "кан. 5л"] (merged: container and volume match)
         *  2. bucket :канистра:#20:л -> ["канистра 20 л"]           (separated: different number 20 != 5)
         *  3. bucket :бочка:#20:л    -> ["бочка 20 л"]              (separated: different container бочка != канистра)
         *  4. bucket тыс::шт#        -> ["тыс. шт."]                (separated: scale multiplier тыс)
         *  5. bucket ::шт#           -> ["шт."]                     (separated: no scale multiplier)
         *
         * Examples of falling back to the safest variant when canonicalName distorts the signature:
         *  1. Loss of volume/number: variants = ["канистра 5 л", "кан. 5л"] (bucket signature = ":канистра:#5:л"),
         *     but proposed canonicalName = "канистра" (signature = ":канистра:#", LLM dropped "5 л").
         *     Fallback: selects the shortest variant (pickSafestCanonical -> "кан. 5л")
         *     and normalizes it via YAML rules (enforceRuleCanonical -> "канистра 5л").
         *  2. Loss of scale multiplier: variants = ["тыс. шт.", "тыс. штук"] (bucket signature = "тыс::шт#"),
         *     but proposed canonicalName = "шт" (signature = "::шт#", LLM dropped "тыс").
         *     Fallback: selects the shortest variant -> "тыс. шт.".
         *  3. After splitting a mixed group: variants = ["канистра 5 л", "бочка 20 л"] with canonicalName = "канистра 5 л".
         *     Problem: for the second bucket ["бочка 20 л"], the name "канистра 5 л" does not match.
         *     Fallback: for the second bucket, its own safe variant is taken -> "бочка 20 л".
         */
        List<UnitGroup> safeGroups = new ArrayList<>();

        for (UnitGroup group : rawGroups) {
            if (group == null || group.variants() == null || group.variants().isEmpty()) {
                continue;
            }

            // Step 1: Partition variants by strict composite signature
            Map<String, List<String>> buckets = new LinkedHashMap<>();
            for (String variant : group.variants()) {
                if (variant == null || variant.isBlank()) {
                    continue;
                }
                String fullSignature = buildFullSignature(variant);
                buckets.computeIfAbsent(fullSignature, k -> new ArrayList<>()).add(variant);
            }

            // Step 2: Verify that the LLM-proposed canonicalName matches each subgroup's signature
            for (Map.Entry<String, List<String>> entry : buckets.entrySet()) {
                String expectedSignature = entry.getKey();
                List<String> validVariants = entry.getValue();

                String proposedCanonical = group.canonicalName() != null ? group.canonicalName().trim() : "";
                String canonicalSignature = buildFullSignature(proposedCanonical);

                if (proposedCanonical.isEmpty() || !expectedSignature.equals(canonicalSignature)) {
                    /* Case 1: Signature mismatch — e.g., LLM proposed "канистра" (":канистра:#") for
                     * ["канистра 5 л", "кан. 5л"] (":канистра:#5:л")
                     */
                    String fallbackCanonical = enforceRuleCanonical(pickSafestCanonical(validVariants));
                    log.warn("Guardrail adjusted canonical name: '{}' -> '{}' for variants {}",
                            proposedCanonical, fallbackCanonical, validVariants);
                    safeGroups.add(new UnitGroup(fallbackCanonical, validVariants));
                } else {
                    /* Case 2: Signature matches, but formatting may differ from YAML rules — e.g.,
                     * "шт." -> "шт", "кан." -> "канистра"
                     */
                    String enforcedCanonical = enforceRuleCanonical(proposedCanonical);
                    if (!enforcedCanonical.equals(proposedCanonical)) {
                        log.info("Guardrail enforced YAML canonical name: '{}' -> '{}' for variants {}",
                                proposedCanonical, enforcedCanonical, validVariants);
                    }
                    safeGroups.add(new UnitGroup(enforcedCanonical, validVariants));
                }
            }
        }
        return safeGroups;
    }


    // ==================== SIGNATURE & CANONICALIZATION ====================

    /**
     * Builds a composite structural signature in the format:
     * {@code [scale_multiplier]:[container_anchor]:[residual_tokens]:[standalone_unit]#[number:normalized_unit]}.
     * <p>
     * Examples:
     * <ul>
     *     <li>{@code "тыс.шт."}                  &rarr; {@code "тыс:::шт#"}</li>
     *     <li>{@code "млн. куб. м"}              &rarr; {@code "млн:::м3#"}</li>
     *     <li>{@code "10 тыс. м. куб."}          &rarr; {@code "тыс:::#10:м3"}</li>
     *     <li>{@code "1 штука"}                  &rarr; {@code ":::шт#"}</li>
     *     <li>{@code "боч"}                      &rarr; {@code ":бочка::#"}</li>
     *     <li>{@code "канистра 4,5 л"}           &rarr; {@code ":канистра::#4.5:л"}</li>
     *     <li>{@code "канистра 18 л + смазка"}   &rarr; {@code ":канистра:смазка:#18:л"}</li>
     * </ul>
     */
    private String buildFullSignature(String text) {
        if (text == null) {
            return ":::#";
        }
        String lower = text.toLowerCase(Locale.ROOT).trim();
        String[] words = WORD_SPLIT_PATTERN.split(lower);

        // 1. Search for a scale multiplier (e.g., "10 тыс. куб. м" -> "тыс")
        String scalePrefix = Arrays.stream(words)
                .map(NumericGuardrail::resolveScaleMultiplier)
                .filter(s -> !s.isEmpty())
                .findFirst()
                .orElse("");

        // 2. Search for a container / packaging anchor (e.g., "канистра 20 л" or "кан. 20л" -> "канистра")
        String containerAnchor = resolveByRules(words, containerRules, "");
        if (containerAnchor.isEmpty()) {
            // Fuzzy fallback for typos like "канстра" -> "канистра"
            containerAnchor = resolveContainerFuzzy(words)
                    .replaceAll("\\(\\s*(\\d+(?:[.,]\\d+)?\\s+[\\p{L}0-9³²]+)\\s*\\)", " $1 "); // канистра (20 л) -> канистра 20 л

            if (!containerAnchor.isEmpty()) {
                log.debug("Fuzzy matched container typo in '{}' -> '{}'", text, containerAnchor);
            }
        }

        // Check if the entire normalized phrase is already a known multi-word unit (e.g., "погонный метр", "куб м")
        String normalizedPhrase = normalizeUnitSpacing(lower).replaceAll("^(?:тыс|млн|млрд)\\s+", "");
        boolean isKnownUnitPhrase = !resolveByRules(new String[]{normalizedPhrase}, unitRules, "").isEmpty();

        if (containerAnchor.isEmpty() && !isKnownUnitPhrase) {
            for (String word : words) {
                if (word.length() >= 3
                        && !Character.isDigit(word.charAt(0)) // Exclude numeric quantities
                        && SCALE_PREFIX_MAP.get(word) == null // Exclude scale multipliers
                        && !STOP_WORDS.contains(word)
                        && !MIXED_SCRIPT_WORD.matcher(word).matches() // Exclude words with mixed Cyrillic/Latin characters
                        && resolveByRules(new String[]{word}, unitRules, null) == null) {
                    unknownRulesCollector.recordUnknownContainer(word, text);
                }
            }
        }

        // 3. Search for "number + unit" pairs (e.g., "20 л" -> "20:л", "1 штука" -> "1:шт")
        Matcher matcher = NUMBER_AND_UNIT_PATTERN.matcher(lower);
        List<String> numTokens = new ArrayList<>();
        while (matcher.find()) {
            // Extract and normalize the number (group 1)
            String number = matcher.group(1).replace(',', '.');
            if (number.contains(".")) {
                number = number.replaceAll("0+$", "").replaceAll("\\.$", ""); // 1.50 -> 1.5, 1.00 -> 1
            }
            // Extract and normalize the unit if present (group 2)
            String rawUnit = matcher.group(2);
            String normalizedUnit = "";
            if (rawUnit != null && !rawUnit.isBlank()) {
                String cleanUnit = normalizeUnitSpacing(rawUnit);
                String matchedUnit = resolveByRules(new String[]{cleanUnit}, unitRules, null);
                if (matchedUnit != null) {
                    normalizedUnit = matchedUnit;
                } else {
                    normalizedUnit = cleanUnit;
                    // Record as unknown unit only if it is not already a known container
                    if (resolveByRules(new String[]{cleanUnit}, containerRules, null) == null) {
                        unknownRulesCollector.recordUnknownUnit(cleanUnit, text);
                    }
                }
            }
            numTokens.add(number + ":" + normalizedUnit);
        }

        // 4. Search for a standalone measurement unit when no "number + unit" pair was matched (e.g., "тыс.шт." -> "шт")
        boolean hasUnitAttachedToNumber = numTokens.stream()
                .anyMatch(token -> !token.endsWith(":"));
        String standaloneUnit = "";
        if (!hasUnitAttachedToNumber) {
            standaloneUnit = isKnownUnitPhrase
                    ? resolveByRules(new String[]{normalizedPhrase}, unitRules, "")
                    : resolveByRules(words, unitRules, "");
        }

        // 5. Collect unrecognized descriptive tokens (e.g., "смазка" in "канистра 18 л + смазка")
        // so the LLM cannot silently drop trailing modifiers during canonicalization
        List<String> residualTokens = isKnownUnitPhrase
                ? List.of()
                : extractResidualTokens(words, containerAnchor);

        // Collapse standalone "1 <unit>" (e.g., "1 шт", "1 штука") into a bare unit signature
        // when no container, scale multiplier, or extra descriptive tokens are present
        if (containerAnchor.isEmpty() && scalePrefix.isEmpty() && residualTokens.isEmpty() && numTokens.size() == 1) {
            String singleToken = numTokens.get(0);
            if (singleToken.startsWith("1:") && !singleToken.endsWith(":")) {
                return ":::" + singleToken.substring(2) + "#";
            }
        }

        String residualPart = String.join("_", residualTokens);
        return scalePrefix + ":" + containerAnchor + ":" + residualPart + ":" + standaloneUnit + "#" + String.join(",", numTokens);
    }

    /**
     * Extracts sorted residual words that do not match any known container, unit, scale multiplier,
     * number, or stop word. Preserves arbitrary trailing qualifiers (e.g., "+ смазка", "и смазка 200г")
     * inside the structural signature.
     */
    private List<String> extractResidualTokens(String[] words, String resolvedContainer) {
        List<String> residuals = new ArrayList<>();
        for (String word : words) {
            if (word.isEmpty()
                    || Character.isDigit(word.charAt(0))
                    || STOP_WORDS.contains(word)
                    || !resolveScaleMultiplier(word).isEmpty()) {
                continue;
            }
            // Skip known containers and measurement units
            if (resolveByRules(new String[]{word}, containerRules, null) != null
                    || resolveByRules(new String[]{word}, unitRules, null) != null) {
                continue;
            }
            // Skip container typos already resolved via fuzzy matching
            if (!resolvedContainer.isEmpty() && resolvedContainer.equals(resolveContainerFuzzy(new String[]{word}))) {
                continue;
            }
            residuals.add(word);
        }
        residuals.sort(Comparator.naturalOrder());
        return residuals;
    }



    /**
     * Enforces canonical names from YAML rules on {@code proposedCanonical}:
     * 1. Collapses standalone {@code "1 <unit>"} without a container into the bare canonical unit
     *    (e.g., {@code "1 шт"} &rarr; {@code "шт"}, {@code "1 штука"} &rarr; {@code "шт"}).
     * 2. Replaces standalone containers/units (e.g., {@code "бан"} &rarr; {@code "банка"},
     *    {@code "к-т"} &rarr; {@code "комплект"}, {@code "куб. м"} &rarr; {@code "м3"}).
     * 3. Replaces container abbreviations or typos and normalizes units inside compound expressions
     *    (e.g., {@code "бочкка 205 л"} &rarr; {@code "бочка 205 л"}, {@code "порц 2/50 г"} &rarr; {@code "порция 2/50 г"},
     *    {@code "канистра 15 л и смазка 200г"} &rarr; {@code "канистра 15 л и смазка 200 г"}).
     */
    private String enforceRuleCanonical(String proposedCanonical) {
        if (proposedCanonical == null || proposedCanonical.isBlank()) {
            return "";
        }
        String lower = proposedCanonical.toLowerCase(Locale.ROOT).trim();
        String normalized = normalizeUnitSpacing(lower);

        // 0. Collapse standalone "1 <unit>" without container or extra qualifiers (e.g., "1 шт", "1 штука" -> "шт")
        Matcher loneOneMatcher = LONE_ONE_WITH_UNIT_PATTERN.matcher(normalized);
        if (loneOneMatcher.matches()) {
            String candidateUnit = loneOneMatcher.group(1).trim();
            boolean hasScale = Arrays.stream(WORD_SPLIT_PATTERN.split(candidateUnit))
                    .anyMatch(w -> !resolveScaleMultiplier(w).isEmpty());
            if (!hasScale) {
                String canonicalUnit = resolveByRules(new String[]{candidateUnit}, unitRules, null);
                if (canonicalUnit != null) {
                    return canonicalUnit;
                }
            }
        }

        // 1. Standalone container or unit match (no digits present)
        if (!normalized.matches(".*\\d.*")) {
            // Check exact container rules (handles hyphenated aliases like "к-т" -> "комплект")
            String canonicalContainer = resolveByRules(new String[]{normalized}, containerRules, null);
            if (canonicalContainer != null) {
                return canonicalContainer;
            }
            // Check fuzzy container match for standalone typos (e.g., "бочкка" -> "бочка")
            String fuzzyContainer = resolveContainerFuzzy(WORD_SPLIT_PATTERN.split(normalized));
            if (!fuzzyContainer.isEmpty()) {
                return fuzzyContainer.toLowerCase(Locale.ROOT);
            }
            // Check standalone measurement unit match (excluding scale multipliers like "тыс. шт")
            String[] words = WORD_SPLIT_PATTERN.split(normalized);
            boolean hasScale = Arrays.stream(words).anyMatch(w -> !resolveScaleMultiplier(w).isEmpty());
            if (!hasScale) {
                String canonicalUnit = resolveByRules(new String[]{normalized}, unitRules, null);
                if (canonicalUnit != null) {
                    return canonicalUnit;
                }
            }
            return lower;
        }

        // 2. Normalize compound expressions containing numbers, containers, and units
        // (e.g., "канистра 4л", "пара (2 шт)", "порц 2/50 г", "канистра 15 л и смазка 200г")
        String result = lower;

        // 2a. Normalize leading container word using exact YAML rules or fuzzy matching
        String[] spaceTokens = result.split("\\s+", 2);
        String firstWordClean = WORD_SPLIT_PATTERN.matcher(spaceTokens[0]).replaceAll("");
        if (!firstWordClean.isEmpty()) {
            String matchedContainer = resolveByRules(new String[]{firstWordClean}, containerRules, null);
            if (matchedContainer == null) {
                String fuzzyMatch = resolveContainerFuzzy(new String[]{firstWordClean});
                if (!fuzzyMatch.isEmpty()) {
                    matchedContainer = fuzzyMatch;
                }
            }
            if (matchedContainer != null) {
                result = spaceTokens.length > 1
                        ? matchedContainer.toLowerCase(Locale.ROOT) + " " + spaceTokens[1]
                        : matchedContainer.toLowerCase(Locale.ROOT);
            }
        }

        // 2b. Separate attached number-unit pairs ("4л" -> "4 л") and canonicalize units ("литров" -> "л")
        Matcher matcher = COMPOUND_NUM_UNIT_PATTERN.matcher(result);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String numPart = matcher.group(1);
            String rawUnitPart = normalizeUnitSpacing(matcher.group(2));

            // Preserve scale multipliers (e.g., "тыс", "млн") without converting them to base units
            if (!resolveScaleMultiplier(rawUnitPart).isEmpty()) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(numPart + " " + rawUnitPart));
                continue;
            }

            String canonicalUnit = resolveByRules(new String[]{rawUnitPart}, unitRules, rawUnitPart);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(numPart + " " + canonicalUnit));
        }
        matcher.appendTail(sb);

        return sb.toString().replaceAll("\\s+", " ").trim();
    }


    
    // ==================== RULE MATCHING & HELPERS ====================
    
    /**
     * Resolves misspelled or mixed-script tokens (e.g., "паrа" -> "пара", "канстра" -> "канистра")
     * using a hybrid of character bigram Cosine Similarity and Levenshtein edit distance
     * against YAML container rules.
     */
    private String resolveContainerFuzzy(String[] tokens) {
        String bestCanonical = "";
        double bestCosine = 0.0;

        for (String token : tokens) {
            if (token.length() < 3
                    || token.matches(".*\\d.*") // for example, just the volume value
                    || STOP_WORDS.contains(token)
                    || !resolveScaleMultiplier(token).isEmpty() // multipliers like "тыс" or "млн"
                       // An approved unit of measurement like "л" or "шт"
                    || resolveByRules(new String[]{token}, unitRules, null) != null) {
                continue;
            }

            Map<CharSequence, Integer> tokenVector = toBigramVector(token);
            int maxAllowedEdits = token.length() >= 8 ? 2 : 1;
            // For 3-char words, require >= 0.50 (1 matching boundary bigram);
            // for 4-char words, 1 inner edit yields 1/3 ≈ 0.333 bigram cosine;
            // for >= 5 chars, require >= 0.65
            double minCosine = switch (token.length()) {
                case 3 -> 0.50;
                case 4 -> 0.30;
                default -> 0.65;
            };


            for (StemRule rule : containerRules) {
                List<String> targets = new ArrayList<>();
                targets.add(rule.canonical().toLowerCase(Locale.ROOT));
                if (rule.stemPrefix() != null && rule.stemPrefix().length() >= 3) {
                    targets.add(rule.stemPrefix().toLowerCase(Locale.ROOT));
                }

                for (String candidate : targets) {
                    if (candidate.length() < 3) {
                        continue;
                    }
                    // For short words (3-4 chars), require matching first character to prevent collisions (e.g., "бак" vs "пак")
                    if (token.length() < 5 && token.charAt(0) != candidate.charAt(0)) {
                        continue;
                    }

                    int distance = LEVENSHTEIN.apply(token, candidate);
                    if (distance <= maxAllowedEdits) {
                        double cosine = COSINE_SIMILARITY.cosineSimilarity(tokenVector, toBigramVector(candidate));
                        if (cosine >= minCosine && cosine > bestCosine) {
                            bestCosine = cosine;
                            bestCanonical = rule.canonical();
                        }
                    }
                }
            }
        }
        return bestCanonical;
     }
     
     /**
      * Iterates through the given tokens and returns the canonical value of the first matching
      * {@link StemRule}, or {@code defaultValue} if no match is found.
      */
      private String resolveByRules(String[] tokens, List<StemRule> rules, String defaultValue) {
         for (String token : tokens) {
              if (token.isEmpty()) {
                  continue;
              }
              for (StemRule rule : rules) {
                   if (rule.matches(token)) {
                       return rule.canonical();
                   }
              }
         }
         return defaultValue;
      }
      
      /**
       * Resolves a single word token into a canonical scale multiplier
       * (e.g., "тыс" from "туба 15 мл 1 тыс. шт.", returns "" if none).
       */
      private static String resolveScaleMultiplier(String word) {
        for (Map.Entry<String, String> entry : SCALE_PREFIX_MAP.entrySet()) {
             if (word.startsWith(entry.getKey())) {
                 return entry.getValue();
             }
        }
        return "";
     }
     
      /**
       * Picks the shortest non-blank variant as a safe fallback canonical name.
       */
      private String pickSafestCanonical(List<String> validVariants) {
        return validVariants.stream().map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .min(Comparator.comparingInt(String::length))
                            .orElse(validVariants.get(0).trim());
        }
      
      /**
       * Replaces dots with spaces, trims, and collapses consecutive whitespace into a single space
       * (e.g., "шт." -> "шт", "куб.  м" -> "куб м").
       */
       private String normalizeUnitSpacing(String raw) {
         return raw.replace(".", " ").trim().replaceAll("\\s+", " ");
       }
       
       /**
        * Converts YAML configuration entries into internal {@link StemRule} objects.
        * <pre>{@code
        * RuleEntry("м3", "кубометр", ["м3", "м³", "куб м"]) ->
        *     StemRule(
        *         "м3",                         // canonical name
        *         "кубометр",                   // stem
        *         String[]{"м3", "м³", "куб м"} // aliases
        *     )
        * }</pre>
        */
       private static List<StemRule> toStemRules(List<UnitRulesConfig.RuleEntry> entries) {
           return entries.stream()
                   .map(entry -> new StemRule(
                           entry.canonical(),
                           entry.stem(),
                           entry.aliases().toArray(String[]::new)
                   ))
                   .toList();
       }
       
         
       // ==================== NESTED TYPES ====================

       /**
        * Rule matching either:
        * <ul>
        *     <li>A word stem prefix (covering all Russian inflections, e.g., {@code "банки"} &rarr; {@code "банк"})</li>
        *     <li>An exact normalized alias (e.g., {@code "бан"})</li>
        * </ul>
        */
       private record StemRule(String canonical, String stemPrefix, Set<String> exactAliases) {
           StemRule(String canonical, String stemPrefix, String... aliases) {
               this(canonical, stemPrefix, Set.of(aliases));
           }

           boolean matches(String token) {
               return (stemPrefix != null && !stemPrefix.isEmpty() && token.startsWith(stemPrefix))
                       || exactAliases.contains(token);
           }
       }

}                            
