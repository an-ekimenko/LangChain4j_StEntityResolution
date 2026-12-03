package by.beloil.ai.mdm.config;

import java.util.List;
import java.util.Objects;


/**
 * Configuration model for loading measurement unit normalization rules from YAML.
 */
public record UnitRulesConfig(List<RuleEntry> unitRules) {

    public UnitRulesConfig {
        unitRules = unitRules != null ? List.copyOf(unitRules) : List.of();
    }

    /**
     * Single rule entry mapping a canonical unit to its stem prefix and short aliases.
     */
    public record RuleEntry(String canonical, String stem, List<String> aliases) {
        public RuleEntry {
            Objects.requireNonNull(canonical, "canonical must not be null");
            Objects.requireNonNull(stem, "stem must not be null");
            aliases = aliases != null ? List.copyOf(aliases) : List.of();
        }
    }
}
