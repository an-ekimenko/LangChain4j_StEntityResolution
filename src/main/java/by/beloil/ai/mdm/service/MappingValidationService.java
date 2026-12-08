package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.UnitDictionaryEntity;
import by.beloil.ai.mdm.model.VerificationVerdict;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-stage validation pipeline that audits candidate unit of measurement mappings
 * before persisting them to the MDM dictionary.
 * <p>
 * Combines fast deterministic heuristics (exact match bypass, unauthorized Latin script detection,
 * forbidden token checks, scale multiplier protection, Jaro-Winkler lexical similarity) with an isolated
 * LLM-as-a-Judge verification step ({@link UnitVerifierAgent}), routing suspicious or failed mappings
 * to a quarantine state ({@link DictionaryStatus#NEEDS_REVIEW}).
 */
@Slf4j
@Singleton
public class MappingValidationService {

    // External LLM/AI agent used for semantic verification of ambiguous unit matches
    private final UnitVerifierAgent verifierAgent;

    // --- Fast lookup & disambiguation helpers ---

    // Recognized short canonical symbols for O(1) exact lookup (e.g., "шт", "кг", "л", "м", "мм", "м3").
    private final Set<String> standardShortUnits;

    // Single-letter unit rules (e.g., "л", "м") to prevent false prefix matches on full words like "лист" or "металл".
    private final Map<String, UnitRulesConfig.RuleEntry> singleLetterUnitRules;

    // Fuzzy string matcher used to recognize units with minor typos (e.g., matching "каниста" to "канистра").
    private final JaroWinklerSimilarity jaroWinkler = new JaroWinklerSimilarity();


    // Precompiled pattern for detecting Latin characters
    private static final Pattern LATIN_PATTERN = Pattern.compile(".*[a-zA-Z]+.*");
    
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+(?:[.,]\\d+)?");
    
    
    // Matches unit abbreviations with superscript digits (e.g., "м2", "м3", "см2", "мм3")
    private static final Pattern EXPONENT_UNIT_PATTERN = Pattern.compile("(?<![\\p{L}0-9])([а-яё]{1,3})([23])(?![\\p{L}0-9])");



    // Disallowed placeholder or refusal tokens that indicate LLM hallucinations
    private static final Set<String> FORBIDDEN_TOKENS = Set.of(
            "null", "unknown", "неизвестно", "ошибка", "error", "n/a"
    );

    // Scale multipliers that must never be dropped or altered
    private static final List<String> SCALE_MULTIPLIERS = List.of("тыс", "млн", "млрд");

    @Inject
    public MappingValidationService(
            UnitVerifierAgent verifierAgent,
            UnitRulesConfig unitConfig,
            ContainerRulesConfig containerConfig) {
        this.verifierAgent = verifierAgent;

        // Merges all canonical names from unit-rules.yml and container-rules.yml (e.g., "кг", "м3", "канистра")
        Set<String> mergedUnits = new HashSet<>();

        // Maps single-letter canonical units to their rules from unit-rules.yml
        // (e.g., "м" -> RuleEntry("м", "метр", ["м", "м."]), "л" -> RuleEntry("л", "литр", ["л", "л."]))
        Map<String, UnitRulesConfig.RuleEntry> singleLetters = new HashMap<>();

        // Extract canonical measurement units and index single-letter ones separately
        for (UnitRulesConfig.RuleEntry rule : unitConfig.unitRules()) {
            String canonical = rule.canonical().toLowerCase(Locale.ROOT);
            mergedUnits.add(canonical);
            if (canonical.length() == 1) {
                singleLetters.put(canonical, rule);
            }
        }

        // Extract canonical container/packaging names
        for (UnitRulesConfig.RuleEntry rule : containerConfig.containerRules()) {
            mergedUnits.add(rule.canonical().toLowerCase(Locale.ROOT));
        }

        this.standardShortUnits = Set.copyOf(mergedUnits);
        this.singleLetterUnitRules = Map.copyOf(singleLetters);
    }

    
    /**
     * Validates a proposed raw-to-canonical unit mapping and constructs a {@link UnitDictionaryEntity}
     * with an appropriate lifecycle status ({@code AUTO_VERIFIED} or {@code NEEDS_REVIEW}) and audit reason.
     *
     * @param dirtyName        the raw, unnormalized unit spelling
     * @param canonicalName    the proposed standardized canonical designation
     * @param isKnownCanonical {@code true} if the canonical name already existed in the approved dictionary
     * @return populated {@link UnitDictionaryEntity} ready for persistence
     */
    public UnitDictionaryEntity validateAndBuildEntity(String dirtyName, 
    		                                           String canonicalName, 
    		                                           //boolean isKnownCanonical
    		                                           Set<String> existingCanonicals) {
        String cleanDirty = dirtyName.trim();
        String cleanCanonical = canonicalName
                .toLowerCase(Locale.ROOT)
                /* Separates numerical values from letters/units of measurement written together with them
                 * (including the square ² and cube ³ symbols) with a space (e.g., "1,5л" -> "1,5 л").
                 */
                .replaceAll("(\\d+(?:[.,]\\d+)?)([\\p{L}³²]+)", "$1 $2")
                .replaceAll("\\s+", " ")
                .trim();
        
        boolean isKnownCanonical = existingCanonicals != null && 
        		                   existingCanonicals.contains(cleanCanonical);
        
        // 1a. Check for missing measurement unit after a number (e.g., "бочка 175")
        if (hasBareNumberWithoutUnit(cleanCanonical)) {
            List<String> candidates = findDimensionCandidates(cleanCanonical, existingCanonicals);
            String hint = candidates.isEmpty()
                    ? "No matching canonicals with explicit unit found in dictionary"
                    : "Suggested canonicals from dictionary: " + String.join(", ", candidates);
            return quarantine(cleanDirty, cleanCanonical,
                    "Missing measurement unit after number. " + hint);
        }
        
        // 1b. Identical pair (no substitution needed) — auto-approve immediately without invoking the LLM judge
        if (cleanDirty.equals(cleanCanonical)) {
            return new UnitDictionaryEntity(cleanDirty, cleanCanonical, DictionaryStatus.AUTO_VERIFIED, "Exact match (no change required)");
        }
        
       
        // 2. Block unauthorized transliteration or translation into Latin script (e.g., "компл" -> "comp")
        if (LATIN_PATTERN.matcher(cleanCanonical).matches()) {
            return quarantine(cleanDirty, cleanCanonical, "Latin characters are not allowed in canonical unit name");
        }

        // 3. Check for forbidden placeholder words or refusal hallucinations (e.g., "б/у" -> "неизвестно" or "null")
        String lowerDirty = cleanDirty.toLowerCase(Locale.ROOT);
        String lowerCanonical = cleanCanonical.toLowerCase(Locale.ROOT);
        for (String forbidden : FORBIDDEN_TOKENS) {
            if (lowerCanonical.contains(forbidden)) {
                return quarantine(cleanDirty, cleanCanonical, "Forbidden token detected: " + forbidden);
            }
        }

        // 4a. Guard against dropping or altering scale multipliers (e.g., "тыс.шт." -> "шт", "млн. руб" -> "руб")
        for (String multiplier : SCALE_MULTIPLIERS) {
            if (lowerDirty.contains(multiplier) != lowerCanonical.contains(multiplier)) {
                return quarantine(cleanDirty, cleanCanonical,
                        String.format("Scale multiplier mismatch ('%s'): cannot drop or alter order of magnitude", multiplier));
            }
        }

        // 4b. Guard against dropping or altering numeric quantities (e.g., "штука 180 грамм" -> "шт", "канистра 20 л" -> "канистра")
        String dirtyNumbers = extractNormalizedNumbers(lowerDirty);       // e.g., "канистра 4,5 л" -> "4.5"
        String canonicalNumbers = extractNormalizedNumbers(lowerCanonical); // e.g., "канистра 4.5 л" -> "4.5"
        if (!dirtyNumbers.equals(canonicalNumbers)) {
            return quarantine(cleanDirty, cleanCanonical,
                    String.format("Numeric quantity mismatch ('%s' vs '%s'): cannot drop or alter numbers",
                            dirtyNumbers, canonicalNumbers));
        }

        // 5. Lexical similarity check (e.g., blocks "рулон" -> "коробка", but allows "штука" -> "шт" via standardShortUnits)
        double similarity = computeNormalizedSimilarity(cleanDirty, cleanCanonical);
        boolean isBasicShortUnit = standardShortUnits.contains(lowerCanonical);
        if (!isBasicShortUnit && similarity < 0.72) {
            return quarantine(cleanDirty, cleanCanonical,
                    String.format(Locale.ROOT, "Low lexical similarity (Jaro-Winkler = %.2f < 0.72)", similarity));
        }

        // 6. Guard against erroneously collapsing full words (e.g., "лист" into a single-letter unit "л")
        if (cleanCanonical.length() == 1 && singleLetterUnitRules.containsKey(lowerCanonical)) {
            // Example rule: RuleEntry("л", "литр", ["л"])
            UnitRulesConfig.RuleEntry rule = singleLetterUnitRules.get(lowerCanonical);
            String normalizedSource = lowerDirty.replace(".", " ").trim().replaceAll("\\s+", " ");

            boolean isAllowed = (!rule.stem().isEmpty() && normalizedSource.startsWith(rule.stem())) // "лист" does not start with "литр"
                    || rule.aliases().contains(normalizedSource);                                   // ["л"] does not contain "лист"

            if (!isAllowed) { // Guard triggered: quarantine the unverified mapping
                return quarantine(cleanDirty, cleanCanonical,
                        String.format("Blocked unverified collapse into single-letter unit '%s'", cleanCanonical));
            }
        }

        /* 7. Isolated semantic audit via LLM-as-a-Judge for non-trivial substitutions
         * (e.g., verifying "кубический метр" -> "м3" or "пог. м" -> "м")
         */
        try {
            VerificationVerdict verdict = verifierAgent.verifyPair(cleanDirty, cleanCanonical);
            if (verdict == null || !verdict.isValid()) {
                String judgeReason = (verdict != null && verdict.reason() != null)
                        ? verdict.reason()
                        : "Rejected by LLM-as-a-Judge";
                return quarantine(cleanDirty, cleanCanonical, "LLM Judge: " + truncate(judgeReason, 220));
            }
            String approvedReason = String.format(Locale.ROOT, "Verified (sim=%.2f, known=%s): %s",
                    similarity, isKnownCanonical, truncate(verdict.reason(), 180));
            return new UnitDictionaryEntity(cleanDirty, cleanCanonical, DictionaryStatus.AUTO_VERIFIED, approvedReason);

        } catch (Exception ex) {
            log.warn("LLM judge invocation failed for pair '{}' -> '{}'. Sending to quarantine.", cleanDirty, cleanCanonical, ex);
            return quarantine(cleanDirty, cleanCanonical, "LLM Judge timeout/error: " + truncate(ex.getMessage(), 200));
        }
        
    }

    // Extracts and normalizes numbers in order of appearance (e.g., "фл. 1,50 л" -> "1.5", ignoring "м3"/"м2")
    private static String extractNormalizedNumbers(String text) {
        String withoutUnitExponents = EXPONENT_UNIT_PATTERN.matcher(text).replaceAll("$1");
        List<String> nums = new ArrayList<>();
        Matcher m = NUMBER_PATTERN.matcher(withoutUnitExponents);

        while (m.find()) {
            String num = m.group().replace(',', '.');
            if (num.contains(".")) {
                num = num.replaceAll("0+$", "").replaceAll("\\.$", "");
            }
            nums.add(num);
        }
        return String.join(" ", nums);
    }


    /**
     * Computes Jaro-Winkler lexical similarity between two unit strings after stripping numbers,
     * periods, and normalizing whitespace so that shared numeric quantities do not artificially
     * inflate similarity when container names are substituted.
     * <p>
     * Examples:
     * <ul>
     *   <li>{@code "емкость 50 л"} vs {@code "бочка 50 л"} &rarr; {@code "емкость л"} vs {@code "бочка л"} (score ~0.65 &lt; 0.72, quarantined)</li>
     *   <li>{@code "бч 200 л"} vs {@code "бочка 200 л"} &rarr; {@code "бч л"} vs {@code "бочка л"} (score ~0.68 &lt; 0.72, quarantined)</li>
     *   <li>{@code "боччка 200лит"} vs {@code "бочка 200 л"} &rarr; {@code "боччка лит"} vs {@code "бочка л"} (score ~0.83 &ge; 0.72, allowed)</li>
     *   <li>{@code "каниста 15 литров"} vs {@code "канистра 15 л"} &rarr; {@code "каниста литров"} vs {@code "канистра л"} (score ~0.84 &ge; 0.72, allowed)</li>
     * </ul>
     *
     * @param s1 first string
     * @param s2 second string
     * @return similarity score in the range {@code [0.0, 1.0]}
     */
    private double computeNormalizedSimilarity(String s1, String s2) {
        String n1 = stripNumbersAndPunctuation(s1);
        String n2 = stripNumbersAndPunctuation(s2);

        // Fallback to raw normalized strings if either input consisted solely of numbers
        if (n1.isEmpty() || n2.isEmpty()) {
            n1 = s1.toLowerCase(Locale.ROOT).replace(".", "").replaceAll("\\s+", " ").trim();
            n2 = s2.toLowerCase(Locale.ROOT).replace(".", "").replaceAll("\\s+", " ").trim();
        }

        Double score = jaroWinkler.apply(n1, n2);
        return score != null ? score : 0.0;
    }

    /**
     * Removes numeric values (integers, decimals, fractions) and punctuation,
     * collapsing extra whitespace into single spaces (e.g., {@code "боччка 200лит"} &rarr; {@code "боччка лит"}).
     *
     * @param text input unit string
     * @return normalized string containing only lexical tokens
     */
    private String stripNumbersAndPunctuation(String text) {
        return text.toLowerCase(Locale.ROOT)
                .replace(".", " ")
                .replaceAll("\\d+(?:[.,/]\\d+)?", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }


    /**
     * Logs a warning and constructs a quarantined {@link UnitDictionaryEntity} with status {@link DictionaryStatus#NEEDS_REVIEW}.
     *
     * @param dirty     raw unit spelling
     * @param canonical proposed canonical designation
     * @param reason    diagnostic explanation for quarantine
     * @return quarantined dictionary entity
     */
    private UnitDictionaryEntity quarantine(String dirty, String canonical, String reason) {
        log.warn("Mapping rule quarantined (NEEDS_REVIEW): '{}' -> '{}'. Reason: {}", dirty, canonical, reason);
        return new UnitDictionaryEntity(dirty, canonical, DictionaryStatus.NEEDS_REVIEW, truncate(reason, 255));
    }


    /**
     * Truncates a string to fit within a maximum database column length, appending an ellipsis if shortened.
     *
     * @param text   input string
     * @param maxLen maximum allowed character length
     * @return truncated string, or empty string if input is {@code null}
     */
    private String truncate(String text, int maxLen) {
        if (text == null) return "";
        return text.length() <= maxLen ? text : text.substring(0, maxLen - 3) + "...";
    }
    
    /**
     * Checks if the string contains a number not followed by a measurement unit
     * (e.g., "бочка 175" -> true, "бочка 175 л" -> false, "порция 2/50 г" -> false, "м3" -> false).
     */
    private boolean hasBareNumberWithoutUnit(String text) {
        // Strip exponent digits attached to unit symbols (e.g., "м3" -> "м", "см2" -> "см")
        // so they are not mistaken for bare numeric quantities
        String withoutUnitExponents = EXPONENT_UNIT_PATTERN.matcher(text).replaceAll("$1");

        Matcher m = Pattern.compile("\\d+(?:[.,/]\\d+)?(?:\\s+[\\p{L}0-9³²]+)?").matcher(withoutUnitExponents);
        while (m.find()) {
            String match = m.group().trim();
            if (!match.matches(".*\\p{L}.*")) {
                return true;
            }
        }
        return false;
    }


    /**
     * Finds approved canonicals in the dictionary starting with the incomplete unit
     * (e.g., for "бочка 175" finds "бочка 175 кг", "бочка 175 л").
     */
    private List<String> findDimensionCandidates(String incompleteCanonical, Set<String> existingCanonicals) {
        if (existingCanonicals == null || existingCanonicals.isEmpty()) {
            return List.of();
        }
        String prefix = incompleteCanonical.toLowerCase(Locale.ROOT).trim() + " ";
        return existingCanonicals.stream()
                .filter(c -> c.toLowerCase(Locale.ROOT).startsWith(prefix))
                .sorted()
                .toList();
    }

}
