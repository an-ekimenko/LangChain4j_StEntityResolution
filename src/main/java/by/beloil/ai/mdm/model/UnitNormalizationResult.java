package by.beloil.ai.mdm.model;

import dev.langchain4j.model.output.structured.Description;
import java.util.List;

/**
 * Represents the result of normalizing and grouping raw units of measurement.
 *
 * @param groups the list of grouped measurement units mapped to their canonical names
 */
@Description("Result of normalization and grouping of units of measurement")
public record UnitNormalizationResult(
    
	@Description("List of grouped units of measurement")
    List<UnitGroup> groups
) {
    /**
     * Represents a single standardized unit of measurement along with its original raw variants.
     *
     * @param canonicalName the standardized reference name of the unit of measurement
     * @param variants      the exact original raw variants from the input list belonging to this canonical unit
     */
    public record UnitGroup(
        
    	@Description("Standardized canonical name of the unit of measurement")
        String canonicalName,
        
        @Description("Original raw variants from the input list without character modifications belonging to this canonical unit")
        List<String> variants
    ) {}
}

