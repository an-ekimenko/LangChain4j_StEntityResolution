package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.UnitDictionaryEntity;
import by.beloil.ai.mdm.model.UnitNormalizationResult;
import by.beloil.ai.mdm.model.VerificationVerdict;
import by.beloil.ai.mdm.repository.MdmUnitRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EntityResolutionPipelineTest {

    private MdmUnitRepository repository;
    private UnitNormalizerAgent normalizerAgent;
    private UnitVerifierAgent verifierAgent;
    private UnknownRulesCollector unknownRulesCollector;
    private EntityResolutionPipeline pipeline;

    @BeforeEach
    void setUp() {
        repository = mock(MdmUnitRepository.class);
        normalizerAgent = mock(UnitNormalizerAgent.class);
        verifierAgent = mock(UnitVerifierAgent.class);
        unknownRulesCollector = mock(UnknownRulesCollector.class);

        AppConfig appConfig = mock(AppConfig.class, RETURNS_DEEP_STUBS);
        when(appConfig.getSpaceType().getLlm().getBatchSize()).thenReturn(20);

        UnitRulesConfig unitConfig = new UnitRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("г", "грамм", List.of("г", "гр")),
                new UnitRulesConfig.RuleEntry("кг", "килограмм", List.of("кг")),
                new UnitRulesConfig.RuleEntry("л", "литр", List.of("л", "лит")),
                new UnitRulesConfig.RuleEntry("шт", "штук", List.of("шт"))
        ));

        ContainerRulesConfig containerConfig = new ContainerRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("канистра", "канистр", List.of("кан")),
                new UnitRulesConfig.RuleEntry("бочка", "боч", List.of("боч")),
                new UnitRulesConfig.RuleEntry("порция", "порц", List.of("порц"))
        ));

        NumericGuardrail guardrail = new NumericGuardrail(unitConfig, containerConfig, unknownRulesCollector);
        MappingValidationService validationService = new MappingValidationService(
                verifierAgent, unitConfig, containerConfig);

        pipeline = new EntityResolutionPipeline(
                repository, normalizerAgent, guardrail, validationService, appConfig);
    }

    @Test
    @DisplayName("End-to-end pipeline flow: filters known keys, normalizes valid typos, and quarantines incomplete units")
    void shouldExecuteFullResolutionWorkflowAndClassifyEntries() {
        String sourceView = "dbo.v_GoodsWholesale_Raw";

        // 1. Existing dictionary entries in DB
        List<UnitDictionaryEntity> existingEntries = List.of(
                new UnitDictionaryEntity("шт.", "шт", DictionaryStatus.AUTO_VERIFIED, "Verified"),
                new UnitDictionaryEntity("боч 175 л", "бочка 175 л", DictionaryStatus.AUTO_VERIFIED, "Verified"),
                new UnitDictionaryEntity("боч 175 кг", "бочка 175 кг", DictionaryStatus.AUTO_VERIFIED, "Verified"),
                new UnitDictionaryEntity("ведро 10 л.", "ведро 10 л", DictionaryStatus.AUTO_VERIFIED, "Verified"),
                new UnitDictionaryEntity("уже в карантине", "неизвестно", DictionaryStatus.NEEDS_REVIEW, "Quarantined")
        );
        when(repository.loadAllDictionaryEntries()).thenReturn(existingEntries);

        // 2. Raw values from view
        when(repository.fetchDistinctDirtyUnits(sourceView)).thenReturn(List.of(
                "шт.",               // already in active dictionary -> skip
                "уже в карантине",   // already in NEEDS_REVIEW -> skip
                "боччка 200лит",     // valid typo -> AUTO_VERIFIED ("бочка 200 л")
                "порц 2/50 гр",      // valid compound fraction -> AUTO_VERIFIED ("порция 2/50 г")
                "бочка 175",         // bare number -> NEEDS_REVIEW with candidates
                "емкость 50 л",      // guardrail prevents false swap to "бочка 50 л", keeps "емкость 50 л"
                "лист"               // guardrail prevents false collapse to "л", keeps "лист"
        ));

        // 3. Mock LLM Normalizer response
        List<UnitNormalizationResult.UnitGroup> llmGroups = List.of(
                new UnitNormalizationResult.UnitGroup("бочка 200 л", List.of("боччка 200лит")),
                new UnitNormalizationResult.UnitGroup("порция 2/50 г", List.of("порц 2/50 гр")),
                new UnitNormalizationResult.UnitGroup("бочка 175", List.of("бочка 175")),
                new UnitNormalizationResult.UnitGroup("бочка 50 л", List.of("емкость 50 л")),
                new UnitNormalizationResult.UnitGroup("л", List.of("лист"))
        );
        when(normalizerAgent.normalizeBatch(anySet(), anyList()))
                .thenReturn(new UnitNormalizationResult(llmGroups));

        // 4. Mock LLM Judge approvals for normalized pairs
        when(verifierAgent.verifyPair("боччка 200лит", "бочка 200 л"))
                .thenReturn(new VerificationVerdict(true, "Valid container typo and unit"));
        when(verifierAgent.verifyPair("порц 2/50 гр", "порция 2/50 г"))
                .thenReturn(new VerificationVerdict(true, "Valid portion fraction"));

        when(repository.getSavedDictionaryEntriesCount()).thenReturn(5);

        // Execute pipeline
        int savedCount = pipeline.execute(sourceView);
        assertEquals(5, savedCount);

        // Verify context filtering passed to LLM Normalizer
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> canonicalsCaptor = ArgumentCaptor.forClass(Set.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> batchCaptor = ArgumentCaptor.forClass(List.class);

        verify(normalizerAgent).normalizeBatch(canonicalsCaptor.capture(), batchCaptor.capture());

        Set<String> passedCanonicals = canonicalsCaptor.getValue();
        assertTrue(passedCanonicals.contains("шт"), "Short canonicals (<= 8 chars) must be included");
        assertTrue(passedCanonicals.contains("бочка 175 л"), "Matching container keyword 'бочка' must be included");
        assertFalse(passedCanonicals.contains("ведро 10 л"), "Unrelated long canonical 'ведро' must be filtered out");
        assertEquals(5, batchCaptor.getValue().size(), "Already known keys must not be sent to LLM");

        // Verify persisted dictionary entities
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UnitDictionaryEntity>> savedEntitiesCaptor = ArgumentCaptor.forClass(List.class);
        verify(repository).saveNewDictionaryEntries(savedEntitiesCaptor.capture());

        Map<String, UnitDictionaryEntity> savedByDirty = savedEntitiesCaptor.getValue().stream()
                .collect(Collectors.toMap(UnitDictionaryEntity::getDirtyName, Function.identity()));

        // 1. Valid typo normalized & verified
        UnitDictionaryEntity barrelEntity = savedByDirty.get("боччка 200лит");
        assertNotNull(barrelEntity);
        assertEquals(DictionaryStatus.AUTO_VERIFIED, barrelEntity.getStatus());
        assertEquals("бочка 200 л", barrelEntity.getCanonicalName());

        // 2. Valid compound fraction normalized & verified
        UnitDictionaryEntity portionEntity = savedByDirty.get("порц 2/50 гр");
        assertNotNull(portionEntity);
        assertEquals(DictionaryStatus.AUTO_VERIFIED, portionEntity.getStatus());
        assertEquals("порция 2/50 г", portionEntity.getCanonicalName());

        // 3. Bare number quarantined with dictionary candidate suggestions
        UnitDictionaryEntity bareNumberEntity = savedByDirty.get("бочка 175");
        assertNotNull(bareNumberEntity);
        assertEquals(DictionaryStatus.NEEDS_REVIEW, bareNumberEntity.getStatus());
        assertTrue(bareNumberEntity.getValidationReason().contains("бочка 175 кг, бочка 175 л"));

        // 4. Guardrail reverted unsafe container substitution ("бочка 50 л" -> "емкость 50 л")
        UnitDictionaryEntity containerSwapEntity = savedByDirty.get("емкость 50 л");
        assertNotNull(containerSwapEntity);
        assertEquals(DictionaryStatus.AUTO_VERIFIED, containerSwapEntity.getStatus());
        assertEquals("емкость 50 л", containerSwapEntity.getCanonicalName());

        // 5. Guardrail reverted unsafe single-letter collapse ("л" -> "лист")
        UnitDictionaryEntity leafEntity = savedByDirty.get("лист");
        assertNotNull(leafEntity);
        assertEquals(DictionaryStatus.AUTO_VERIFIED, leafEntity.getStatus());
        assertEquals("лист", leafEntity.getCanonicalName());

        // LLM Judge was only called for the 2 actual substitutions
        verify(verifierAgent, times(2)).verifyPair(anyString(), anyString());
    }
}
