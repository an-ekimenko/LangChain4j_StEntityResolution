package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.ContainerRulesConfig;
import by.beloil.ai.mdm.config.UnitRulesConfig;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.UnitDictionaryEntity;
import by.beloil.ai.mdm.model.VerificationVerdict;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MappingValidationServiceTest {

    private UnitVerifierAgent verifierAgent;
    private MappingValidationService validationService;

    @BeforeEach
    void setUp() {
        verifierAgent = mock(UnitVerifierAgent.class);

        UnitRulesConfig unitConfig = new UnitRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("г", "грамм", List.of("г", "гр")),
                new UnitRulesConfig.RuleEntry("кг", "килограмм", List.of("кг")),
                new UnitRulesConfig.RuleEntry("л", "литр", List.of("л")),
                new UnitRulesConfig.RuleEntry("шт", "штук", List.of("шт")),
                new UnitRulesConfig.RuleEntry("м3", "кубометр", List.of("м3", "м³")),
                new UnitRulesConfig.RuleEntry("м2", "квадратный метр", List.of("м2", "м²")),
                new UnitRulesConfig.RuleEntry("м", "метр", List.of("м"))
        ));

        ContainerRulesConfig containerConfig = new ContainerRulesConfig(List.of(
                new UnitRulesConfig.RuleEntry("канистра", "канистр", List.of("кан")),
                new UnitRulesConfig.RuleEntry("бочка", "боч", List.of("боч")),
                new UnitRulesConfig.RuleEntry("порция", "порц", List.of("порц")),
                new UnitRulesConfig.RuleEntry("пара", "пар", List.of("пар")),
                new UnitRulesConfig.RuleEntry("бак", "бак", List.of("бак"))
        ));

        validationService = new MappingValidationService(verifierAgent, unitConfig, containerConfig);
    }

    @Test
    @DisplayName("Sends 'бочка 175' to NEEDS_REVIEW with dictionary candidate suggestions")
    void shouldQuarantineIncompleteNumberAndSuggestDictionaryCandidates() {
        Set<String> existingCanonicals = Set.of("бочка 175 л", "бочка 175 кг", "канистра 20 л");

        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "бочка 175", "бочка 175", existingCanonicals);

        assertEquals(DictionaryStatus.NEEDS_REVIEW, entity.getStatus());
        assertTrue(entity.getValidationReason().contains("Missing measurement unit after number"));
        assertTrue(entity.getValidationReason().contains("бочка 175 кг, бочка 175 л"));
        verifyNoInteractions(verifierAgent);
    }

    @Test
    @DisplayName("Auto-verifies exact exponent units like 'м2' -> 'м2' without false bare-number warning")
    void shouldAutoVerifyExactExponentUnits() {
        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "м2", "м2", Set.of("м2", "м3"));

        assertEquals(DictionaryStatus.AUTO_VERIFIED, entity.getStatus());
        assertEquals("м2", entity.getCanonicalName());
        assertEquals("Exact match (no change required)", entity.getValidationReason());
        verifyNoInteractions(verifierAgent);
    }

    @Test
    @DisplayName("Allows 'м. куб.' -> 'м3' without triggering missing unit or numeric mismatch errors")
    void shouldAllowCubicMeterNormalizationToM3() {
        when(verifierAgent.verifyPair("м. куб.", "м3"))
                .thenReturn(new VerificationVerdict(true, "Valid cubic meter abbreviation"));

        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "м. куб.", "м3", Set.of("м3"));

        assertEquals(DictionaryStatus.AUTO_VERIFIED, entity.getStatus());
        assertEquals("м. куб.", entity.getDirtyName());
        assertEquals("м3", entity.getCanonicalName());
        assertTrue(entity.getValidationReason().contains("Verified"));
        verify(verifierAgent).verifyPair("м. куб.", "м3");
    }

    @Test
    @DisplayName("Allows compound fraction 'порц 2/50 гр' -> 'порция 2/50 г' and preserves canonical container name")
    void shouldAllowCompoundFractionWithUnit() {
        when(verifierAgent.verifyPair("порц 2/50 гр", "порция 2/50 г"))
                .thenReturn(new VerificationVerdict(true, "Valid packaging fraction"));

        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "порц 2/50 гр", "порция 2/50 г", Set.of());

        assertEquals(DictionaryStatus.AUTO_VERIFIED, entity.getStatus());
        assertEquals("порц 2/50 гр", entity.getDirtyName());
        assertEquals("порция 2/50 г", entity.getCanonicalName());
        verify(verifierAgent).verifyPair("порц 2/50 гр", "порция 2/50 г");
    }

    @Test
    @DisplayName("Blocks Latin characters in canonical value without calling LLM judge")
    void shouldQuarantineLatinCharactersInCanonical() {
        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "Паrа (2 шт)", "паrа (2 шт)", Set.of());

        assertEquals(DictionaryStatus.NEEDS_REVIEW, entity.getStatus());
        assertTrue(entity.getValidationReason().contains("Latin characters are not allowed"));
        verifyNoInteractions(verifierAgent);
    }

    @Test
    @DisplayName("Blocks numeric changes and dropped scale multipliers")
    void shouldQuarantineNumericAndScaleMismatches() {
        UnitDictionaryEntity numMismatch = validationService.validateAndBuildEntity(
                "канистра 20 л", "канистра 10 л", Set.of());
        assertEquals(DictionaryStatus.NEEDS_REVIEW, numMismatch.getStatus());
        assertTrue(numMismatch.getValidationReason().contains("Numeric quantity mismatch"));

        UnitDictionaryEntity scaleMismatch = validationService.validateAndBuildEntity(
                "тыс. шт.", "шт", Set.of());
        assertEquals(DictionaryStatus.NEEDS_REVIEW, scaleMismatch.getStatus());
        assertTrue(scaleMismatch.getValidationReason().contains("Scale multiplier mismatch"));

        verifyNoInteractions(verifierAgent);
    }

    @Test
    @DisplayName("Blocks collapsing an arbitrary word into a single-letter unit ('лист' -> 'л')")
    void shouldBlockUnverifiedCollapseIntoSingleLetterUnit() {
        UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                "лист", "л", Set.of("л"));

        assertEquals(DictionaryStatus.NEEDS_REVIEW, entity.getStatus());
        assertTrue(entity.getValidationReason().contains("Blocked unverified collapse into single-letter unit 'л'"));
        verifyNoInteractions(verifierAgent);
    }

    @Test
    @DisplayName("Allows typo corrections in container names and attached units ('боччка 200лит' -> 'бочка 200 л')")
    void shouldAllowTypoCorrectionWithPreservedQuantityAndUnit() {
        List<String[]> typoPairs = List.of(
                new String[]{"боччка 200лит", "бочка 200 л"},
                new String[]{"бчка 200 л", "бочка 200 л"},
                new String[]{"каниста 15 литров", "канистра 15 л"},
                new String[]{"канстра 20л", "канистра 20л"}
        );

        for (String[] pair : typoPairs) {
            String raw = pair[0];
            String proposedCanonical = pair[1];
            String expectedCanonical = proposedCanonical.replace("20л", "20 л");

            when(verifierAgent.verifyPair(raw, expectedCanonical))
                    .thenReturn(new VerificationVerdict(true, "Valid typo correction"));

            UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                    raw, proposedCanonical, Set.of());

            assertEquals(DictionaryStatus.AUTO_VERIFIED, entity.getStatus(),
                    () -> "Expected AUTO_VERIFIED status for pair: '" + raw + "' -> '" + expectedCanonical + "'");
            assertEquals(raw.trim(), entity.getDirtyName());
            assertEquals(expectedCanonical, entity.getCanonicalName());
            assertTrue(entity.getValidationReason().contains("Verified"));

            verify(verifierAgent).verifyPair(raw, expectedCanonical);
        }
    }

    @Test
    @DisplayName("Quarantines severe typos or unrecognized container distortions below Jaro-Winkler threshold (below 0.72)")
    void shouldQuarantineSevereTyposBelowSimilarityThreshold() {
        List<String[]> severeTypoPairs = List.of(
                new String[]{"фляга 20 литров", "бочка 20 л"},      // Jaro-Winkler = 0.67
                new String[]{"ящик 15 литров", "канистра 15 л"},   // Jaro-Winkler = 0.63
                new String[]{"щщщ 1 л", "бочка 1 л"}               // Jaro-Winkler = 0.67
        );

        for (String[] pair : severeTypoPairs) {
            String raw = pair[0];
            String canonical = pair[1];

            UnitDictionaryEntity entity = validationService.validateAndBuildEntity(
                    raw, canonical, Set.of());

            assertEquals(DictionaryStatus.NEEDS_REVIEW, entity.getStatus(),
                    () -> "Expected NEEDS_REVIEW status for severe distortion: '" + raw + "' -> '" + canonical + "'");
            assertEquals(raw.trim(), entity.getDirtyName());
            assertEquals(canonical, entity.getCanonicalName());
            assertTrue(entity.getValidationReason().contains("Low lexical similarity (Jaro-Winkler ="),
                    () -> "Unexpected quarantine reason for '" + raw + "': " + entity.getValidationReason());
        }

        verifyNoInteractions(verifierAgent);
    }
}

