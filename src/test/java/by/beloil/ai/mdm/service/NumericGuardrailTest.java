package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.UnitNormalizationResult.UnitGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class NumericGuardrailTest {

    private NumericGuardrail guardrail;

    @BeforeEach
    void setUp() {
        UnitRulesConfig unitConfig = new UnitRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("г", "грамм", List.of("г", "гр")),
                new UnitRulesConfig.RuleEntry("кг", "килограмм", List.of("кг")),
                new UnitRulesConfig.RuleEntry("л", "литр", List.of("л", "литров")),
                new UnitRulesConfig.RuleEntry("шт", "штук", List.of("шт", "штука")),
                new UnitRulesConfig.RuleEntry("м3", "кубометр", List.of("м3", "м³", "куб м")),
                new UnitRulesConfig.RuleEntry("м2", "квадратный метр", List.of("м2", "м²", "кв м")),
                new UnitRulesConfig.RuleEntry("м", "метр", List.of("м"))
        ));

        ContainerRulesConfig containerConfig = new ContainerRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("канистра", "канистр", List.of("кан")),
                new UnitRulesConfig.RuleEntry("бочка", "боч", List.of("боч")),
                new UnitRulesConfig.RuleEntry("порция", "порц", List.of("порц")),
                new UnitRulesConfig.RuleEntry("пара", "пар", List.of("пар")),
                new UnitRulesConfig.RuleEntry("бак", "бак", List.of("бак"))
        ));

        UnknownRulesCollector collector = mock(UnknownRulesCollector.class);
        guardrail = new NumericGuardrail(unitConfig, containerConfig, collector);
    }

    @Test
    @DisplayName("Collapses '1 шт' and '1 штука' into canonical 'шт' and merges with 'шт'")
    void shouldCollapseSingleUnitQuantityIntoBareUnit() {
        List<UnitGroup> rawGroups = List.of(
                new UnitGroup("1 шт", List.of("1 шт", "1 штука", "шт."))
        );

        List<UnitGroup> result = guardrail.validateAndSplit(rawGroups);

        assertEquals(1, result.size());
        assertEquals("шт", result.get(0).canonicalName());
        assertEquals(List.of("1 шт", "1 штука", "шт."), result.get(0).variants());
    }

    @Test
    @DisplayName("Preserves trailing '+ смазка' modifier when LLM attempts to strip it")
    void shouldPreservePlusModifierInCanonicalName() {
        List<UnitGroup> rawGroups = List.of(
                new UnitGroup("канистра 18 л", List.of("канистра 18 л + смазка"))
        );

        List<UnitGroup> result = guardrail.validateAndSplit(rawGroups);

        assertEquals(1, result.size());
        assertEquals("канистра 18 л + смазка", result.get(0).canonicalName());
        assertEquals(List.of("канистра 18 л + смазка"), result.get(0).variants());
    }

    @Test
    @DisplayName("Splits plain 'канистра 18 л' from 'канистра 18 л + смазка' into separate groups")
    void shouldSplitPlainContainerFromContainerWithModifier() {
        List<UnitGroup> rawGroups = List.of(
                new UnitGroup("канистра 18 л", List.of("канистра 18 л", "кан. 18л", "канистра 18 л + смазка"))
        );

        List<UnitGroup> result = guardrail.validateAndSplit(rawGroups);

        assertEquals(2, result.size());

        assertEquals("канистра 18 л", result.get(0).canonicalName());
        assertEquals(List.of("канистра 18 л", "кан. 18л"), result.get(0).variants());

        assertEquals("канистра 18 л + смазка", result.get(1).canonicalName());
        assertEquals(List.of("канистра 18 л + смазка"), result.get(1).variants());
    }

    @Test
    @DisplayName("Preserves compound text with multiple quantities ('канистра 15 л и смазка 200г')")
    void shouldPreserveCompoundExpressionWithMultipleQuantities() {
        List<UnitGroup> rawGroups = List.of(
                new UnitGroup("канистра 15 л", List.of("канистра 15 л и смазка 200г"))
        );

        List<UnitGroup> result = guardrail.validateAndSplit(rawGroups);

        assertEquals(1, result.size());
        assertEquals("канистра 15 л и смазка 200 г", result.get(0).canonicalName());
    }
}
