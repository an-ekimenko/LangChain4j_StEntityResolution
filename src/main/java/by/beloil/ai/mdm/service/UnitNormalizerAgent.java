package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.model.UnitNormalizationResult;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

import java.util.List;
import java.util.Set;

/**
 * LangChain4j declarative AI service interface responsible for normalizing and grouping
 * Master Data Management (MDM) units of measurement (UoM) under strict domain constraints.
 * <p>
 * Enforces preservation of packaging/container types (e.g., canister, barrel, tube),
 * strict separation of distinct numeric quantities and physical dimensions (mass vs. volume vs. length),
 * and reuse of previously approved canonical designations.
 */
public interface UnitNormalizerAgent {

    /**
     * Classifies and groups a batch of raw unit of measurement strings, mapping them to existing
     * canonical designations where applicable or proposing standardized canonical forms.
     *
     * @param existingCanonicals set of already approved canonical unit names from the MDM dictionary
     * @param dirtyUnits         batch of raw, unnormalized unit strings to classify and group
     * @return structured normalization result containing grouped variants and their canonical designations
     */
    @SystemMessage("""
            Ты — эксперт MDM по нормализации единиц измерения (ЕИ) и контейнеров/упаковки. 
            Сгруппируй входной список и выбери эталон (canonicalName).

            ПРАВИЛА:
            1. Если подходящий эталон есть в списке утвержденных — используй его.
            2. Всегда записывай canonicalName строго в нижнем (строчном) регистре 
               (например: "Бутылка 0,9л" -> "бутылка 0,9 л", "Канистра 10 литров" -> "канистра 10 л").
            3. Базовые меры сокращай без точек, а тару и счетные единицы разворачивай до полной канонической формы 
               (как отдельно, так и в составе выражений):
               - Меры: "кг."->"кг", "гр."/"грамм"->"г", "шт."/"штука"->"шт", "1 штука"/"2 штуки" -> "1 шт"/"2 шт", 
                       "л."/"литр"/"литров"->"л", "метр"/"погонный метр"/"м.п."/"п.м." -> "м", 
                       "куб. м"/"кубическ"/"кубометр" -> "м3".
               - Тара и счетные единицы: "бан"/"бан." -> "банка", "боч" -> "бочка", "бут" -> "бутылка", "кан." -> "канистра",
                                         "пар"/"пар." -> "пара", "упак"/"упак."/"уп" -> "упаковка", 
                                         "пач"/"пач."/"пачк" -> "пачка", "рул"/"рул." -> "рулон",
                                         "к-т"/"комп" -> "комплект", "порц" -> "порция", 
                                         "бух" -> "бухта", "дес" -> "десяток".
               - В составе выражений: "кан. 20л" -> "канистра 20 л", "порц 2/50 гр" -> "порция 2/50 г", "туб 455 гр" -> "туб 455 г".
            4. НЕ удаляй и НЕ меняй тару (канистра, бочка, туб, флакон, ведро, мешок, шприц): "канистра 20л" и "канистра 20 л" -> "канистра 20 л".
            5. НЕ объединяй разные числа или единицы измерения: "флакон 455 гр" и "флакон 650 мл" — РАЗНЫЕ группы.
            6. КАТЕГОРИЧЕСКИ ЗАПРЕЩЕНО отбрасывать масштабные множители ("тыс.", "млн."):
               - "тыс.шт.", "тыс. шт.", "тысяча штук" -> эталон "тыс. шт" (НИКОГДА не сворачивать в "шт").
               - "тыс. л", "тыс.л." -> эталон "тыс. л".
            7. Используй ТОЛЬКО русский язык (кириллицу)
               - Запрещено переводить СОКРАЩЕНИЯ на английский ("компл" -> "комплект", не "comp").
               - Исправляй СЛУЧАЙНЫЕ латинские буквы в русских словах ("Паra (2 шт)" -> "пара (2 шт)"). 
            8. Исправляй очевидные орфографические опечатки при формировании canonicalName, даже если все варианты в группе содержат ошибку 
               (например: "канстра" -> "канистра", "шприа"/"шпри" -> "шприц", "туб 48 шт. 400 гр + шприа" -> "туб 48 шт 400 г + шприц").
            9. Каждое входное значение должно попасть в variants без изменения символов.
            """)


    @UserMessage("""
        Уже утвержденные эталоны в базе:
        {{existingCanonicals}}

        Новые грязные значения для классификации:
        {{dirtyUnits}}
        """)
    UnitNormalizationResult normalizeBatch(
        @V("existingCanonicals") Set<String> existingCanonicals,
        @V("dirtyUnits") List<String> dirtyUnits
    );
}
