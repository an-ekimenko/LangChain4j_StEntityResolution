package by.beloil.ai.mdm.config;

import by.beloil.ai.mdm.config.UnitRulesConfig.RuleEntry;
import java.util.List;

/**
 * Pure configuration data holder for packaging and container rules loaded from YAML.
 */
public record ContainerRulesConfig(List<RuleEntry> containerRules) {

    public ContainerRulesConfig {
        containerRules = containerRules != null ? List.copyOf(containerRules) : List.of();
    }
}
