package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.UnitNormalizationResult.UnitGroup;
import com.google.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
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
     * - "15,5 куб. м" -> group(1) = "15,5", group(2) = "куб. м"
     * - "1 тыс. шт."  -> group(1) = "1",    group(2) = "шт."
     * - "100-мм"      -> group(1) = "100",  group(2) = "мм"
     */
    private static final Pattern NUMBER_AND_UNIT_PATTERN = Pattern.compile(
            "(\\d+(?:[.,]\\d+)?)[-\\s]*(?:(?:тыс|млн|млрд)\\.?\\s*)?" +
            "((?:(?:куб|кв|пог)\\.?\\s*)?[\\p{L}0-9³²]+\\.?(?:\\s*(?:куб|кв|пог)\\.?)?)?"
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
     * {@code [scale_multiplier]:[container_anchor]:[standalone_unit]#[number:normalized_unit]}.
     * <p>
     * Examples:
     * <ul>
     *     <li>{@code "тыс.шт."}          &rarr; {@code "тыс::шт#"}</li>
     *     <li>{@code "млн. куб. м"}      &rarr; {@code "млн::м3#"}</li>
     *     <li>{@code "10 тыс. м. куб."}  &rarr; {@code "тыс::#10:м3"}</li>
     *     <li>{@code "1 штука"}          &rarr; {@code "::#1:шт"}</li>
     *     <li>{@code "боч"}              &rarr; {@code ":бочка:#"}</li>
     *     <li>{@code "канистра 4,5 л"}   &rarr; {@code ":канистра:#4.5:л"}</li>
     * </ul>
     */
    private String buildFullSignature(String text) {
        if (text == null) {
            return "::#";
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
            containerAnchor = resolveContainerFuzzy(words);
            if (!containerAnchor.isEmpty()) {
                log.debug("Fuzzy matched container typo in '{}' -> '{}'", text, containerAnchor);
            }
        }

        if (containerAnchor.isEmpty()) {
            // Skip container discovery if the whole phrase is already a known measurement unit (e.g., "погонный метр")
            String normalizedPhrase = normalizeUnitSpacing(lower).replaceAll("^(?:тыс|млн|млрд)\\s+", "");
            boolean isKnownUnitPhrase = !resolveByRules(new String[]{normalizedPhrase}, unitRules, "").isEmpty();

            if (!isKnownUnitPhrase) {
                for (String word : words) {
                    if (word.length() >= 3
                            && !Character.isDigit(word.charAt(0))
                            && SCALE_PREFIX_MAP.get(word) == null
                            && !STOP_WORDS.contains(word)
                            && resolveByRules(new String[]{word}, unitRules, null) == null) {
                            	unknownRulesCollector.recordUnknownContainer(word, text);
                            }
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
               number = number.replaceAll("0+$", "").replaceAll("\\.$", "");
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
            String normalizedPhrase = normalizeUnitSpacing(lower)
                    .replaceAll("^(?:тыс|млн|млрд)\s+", "");
            standaloneUnit = resolveByRules(new String[]{normalizedPhrase}, unitRules, "");
            if (standaloneUnit.isEmpty()) {
                standaloneUnit = resolveByRules(words, unitRules, "");
            }
        }
        
        
        return scalePrefix + ":" + containerAnchor + ":" + standaloneUnit + "#" + String.join(",", numTokens);
    }
     
    /**
     * Enforces canonical names from YAML rules on {@code proposedCanonical}:
     * 1. Replaces standalone containers/units (e.g., "бан" -> "банка", "к-т" -> "комплект", "куб. м" -> "м3").
     * 2. Replaces container abbreviations or typos inside compound expressions
     *    (e.g., "бочкка 205 л" -> "бочка 205 л", "туб 100 мл" -> "туба 100 мл", "порц 2/50 г" -> "порция 2/50 г").
     */
    private String enforceRuleCanonical(String proposedCanonical) {
        if (proposedCanonical == null || proposedCanonical.isBlank()) {
            return proposedCanonical;
        }
        String lower = proposedCanonical.toLowerCase(Locale.ROOT).trim();
        String normalized = normalizeUnitSpacing(lower);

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
                return fuzzyContainer;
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
            return proposedCanonical;
        }

        // 2. Compound expression with numbers (e.g., "бочкка 205 л", "туб 100 мл", "порц 2/50 г"):
        // Replace the leading container word if it matches containerRules or fuzzy typo threshold
        String[] spaceTokens = proposedCanonical.trim().split("\\s+", 2);
        String firstWordRaw = spaceTokens[0].toLowerCase(Locale.ROOT).replace(".", "");
        String firstWordClean = WORD_SPLIT_PATTERN.matcher(firstWordRaw).replaceAll("");

        if (!firstWordClean.isEmpty()) {
            // Try preserving hyphens first (e.g., "к-т"), then fallback to stripped word
            String matchedContainer = resolveByRules(new String[]{firstWordRaw, firstWordClean}, containerRules, null);
            if (matchedContainer == null) {
                String fuzzyMatch = resolveContainerFuzzy(new String[]{firstWordClean});
                if (!fuzzyMatch.isEmpty()) {
                    matchedContainer = fuzzyMatch;
                }
            }
            if (matchedContainer != null && !matchedContainer.equalsIgnoreCase(spaceTokens[0])) {
                return spaceTokens.length > 1
                        ? matchedContainer + " " + spaceTokens[1]
                        : matchedContainer;
            }
        }

        return proposedCanonical;
    }

    
    // ==================== RULE MATCHING & HELPERS ====================
    /**
     * Fuzzy fallback for matching misspelled container words (e.g., "канстра" -> "канистра")
     * when exact stem/alias matching finds nothing. 
     * Strictly restricted to words >= 5 chars with high lexical similarity (>= 0.90)
     * to avoid false positives like "банка" vs "бочка".
     */
     private String resolveContainerFuzzy(String[] tokens) {
        String bestCanonical = "";
        double bestScore = 0.0;
        for (String token : tokens) {
             // Guardrails: ignore short words (< 5 chars), numbers, and stop-words
             if (token.length() < 5 || token.matches(".\\d.") || STOP_WORDS.contains(token)) {
                 continue;
             }
             int maxAllowedEdits = token.length() >= 8 ? 2 : 1;
             for (StemRule rule : containerRules) {
                  String candidate = rule.canonical().toLowerCase(Locale.ROOT);
                  if (candidate.length() < 5) {
                      continue;
                  }
                  int distance = LEVENSHTEIN.apply(token, candidate);
                  if (distance <= maxAllowedEdits) {
                      Double score = JARO_WINKLER.apply(token, candidate);
                      if (score != null && score >= 0.90 && score > bestScore) {
                          bestScore = score;
                          bestCanonical = rule.canonical();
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
         return raw.replace(".", " ").trim().replaceAll("\s+", " ");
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
