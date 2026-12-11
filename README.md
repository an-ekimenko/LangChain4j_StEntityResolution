# LangChain4j_StEntityResolution

**An enterprise-grade, deterministic-guarded AI integration service for automated Master Data Management (MDM) entity resolution, powered by Java 17, LangChain4j, local LLM inference (Ollama), and Google Guice 7.**

The service resolves unstandardized 1C ERP unit variants into canonical MDM standards for **SAP BW/4HANA** using a centrally governed dictionary (`MDM_Unit_Dictionary`), structured JSON (`qwen2.5:7b`), hybrid guardrails, and an **LLM-as-a-Judge** verification pipeline

---

## 🎯 Business Context & Data Flow Architecture

### The Problem
Legacy ERP systems (1C) periodically overwrite staging tables (`GoodsWholesale` and `SpaceType`) every few hours, wiping out any manual or script-based fixes. Meanwhile, unstandardized text variants (`"к-т"`, `"туб.15 мл"`, `"т.штук"`, `"пг/метр"`, `"кан. 4,5 л"`, `"бочЧк. 200л"`, `"Поrц. 150 грам"`) fragment analytical reporting in **SAP BW/4HANA**.

### The Solution: Non-Destructive Enrichment Layer

Rather than mutating volatile staging tables, the service applies a centralized **MDM reference dictionary** (`MDM_Unit_Dictionary`) to map raw entries to canonical units on the fly:

1. **Extraction & Filtering**: Extracts distinct raw names from staging views and filters out already known keys present in `MDM_Unit_Dictionary`.
2. **AI Resolution**: Routes new variants to LangChain4j and local Ollama (`qwen2.5:7b`) to generate structured JSON mappings.
3. **Guardrails & Auditing**: Validates outputs via `NumericGuardrail` (YAML rules, bigram cosine, and Levenshtein distance) and `MappingValidationService` (YAML guards and LLM-as-a-Judge).
4. **Moderation & Ingestion**: Routes verified mappings into `MDM_Unit_Dictionary` while quarantining uncertain records. Downstream SAP BW/4HANA DTP processes perform a `LEFT JOIN` lookup to resolve entity names.

```text
[1C ERP (3h Full Overwrite)]
       │
       ▼
[Staging Views] ──► (1) Extract DISTINCT st_Name ──► Filter [MDM_Unit_Dictionary]
                                                              │
                                                      [Only New Variants]
                                                              │
                                                              ▼
                                              [LangChain4j + Ollama (qwen2.5:7b)]
                                                              │
                                                              ▼
                                              [NumericGuardrail & Validation]
                                              ┌───────────────┴───────────────┐
                                              ▼                               ▼
                                       [AUTO_VERIFIED]                 [NEEDS_REVIEW]
                                              │                               │
                                              ▼                               ▼
                                     [MDM_Unit_Dictionary]           (Quarantined for review)
                                              │                               │
                                              └───────────────┬───────────────┘
                                                              ▼
                                     [Final Views: LEFT JOIN with Dictionary]
                                                              │
                                                              ▼
                                                  [SAP BW/4HANA DTP Processes]
```

### Core Storage Entities
* **`MDM_Unit_Dictionary`:** Caches normalization rules to minimize LLM inference calls.

---

## 🛡️ Key Engineering Features

* **Incremental Dictionary Caching & Governance Lifecycle (`MDM_Unit_Dictionary`):** Deduplicates units of measure prior to LLM inference and manages mappings through a 4-state `DictionaryStatus` lifecycle with `ValidationReason` audit logs: active normalization states (`AUTO_VERIFIED`, manually `APPROVED`), a quarantine state (`NEEDS_REVIEW`), and excluded mappings (`REJECTED`).
* **Deterministic Composite Guardrails & Externalized Rules (`NumericGuardrail`):**
  - **External YAML Rule Engines:** Externalizes measurement unit and container dictionaries into `config/unit-rules.yml` and `config/container-rules.yml` to enable rule updates without recompilation.
  - **Composite Signature & Compound Canonical Enforcement:** Uses structural signatures (`[scale_multiplier]:[container_anchor]:[standalone_unit]#[number:normalized_unit]`) to prevent collisions, enforces lowercase canonical forms, separates attached numbers and units (e.g., `"1,5л"` &rarr; `"1,5 л"`), and normalizes embedded units across standalone tokens and compound expressions.
  - **Hybrid Vector & Edit-Distance Container Matching:** Combines character bigram cosine similarity and Levenshtein edit distance (e.g., `"канстра"` &rarr; `"канистра"`, `"боччка"` &rarr; `"бочка"`) to repair misspelled packaging tokens against YAML rules while preventing false positives on short words.
  - **Automated Rule Discovery (`UnknownRulesCollector`):** Tracks unrecognized measurement units and container tokens in real time (`logs/unknown-units.log`) and automatically generates frequency-ranked YAML templates (`logs/unit-rules-candidates.yml` and `logs/container-rules-candidates.yml`) formatted for direct insertion into production configs and LLM prompts.
* **Multi-Stage Mapping Verification (`MappingValidationService`):**
  - **Config-Driven Canonical, Numeric & Single-Letter Protection:** Loads and validates the full unit and container registries (`standardShortUnits`) from `config/unit-rules.yml` and `config/container-rules.yml`, automatically filtering single-character unit rules (`canonical.length() == 1`) from `unit-rules.yml` into a strict whitelist (`singleLetterUnitRules`). Preserves scale multipliers (`тыс`, `млн`, `млрд`) and exact numeric quantities (blocking drops like `"штука 180 грамм"` &rarr; `"шт"`), while preventing invalid collapses of full words into single-letter units (e.g., `"лист"` &rarr; `"л"`) via stem and alias checks.
  - **Strict Cyrillic & Number-Stripped Lexical Auditing:** Enforces Cyrillic MDM standards by quarantining Latin characters (e.g., rejecting `"comp"` for `"компл"` or replacing `"паrа"` with `"пара"`) and evaluating string similarity via `JaroWinklerSimilarity` after stripping numeric values to prevent quantity or container suffixes from distorting scores.
  - **LLM-as-a-Judge (`UnitVerifierAgent`):** Executes secondary AI validation on non-trivial substitutions (`DirtyName != CanonicalName`) to confirm semantic, dimensional, and packaging accuracy (e.g., approving `"погонный метр"` &rarr; `"м"` and `"туб 400 гр"` &rarr; `"туб 400 г"`, while rejecting `"туб 400 мл"` &rarr; `"туб 400 г"` or `"канистра 20 л"` &rarr; `"бочка 20 л"`).
* **CPU-Optimized Inference & Resilient Batch Checkpointing:** Utilizes native Ollama JSON mode (`.format("json")`, `temperature = 0.0`), dynamic context filtering (`relevantCanonicals`), and small LLM inference batches (`batch_size: 5`). To prevent data loss on unexpected failures, normalized mappings are periodically persisted into `MDM_Unit_Dictionary` in incremental checkpoints of 50 records via `HibernateBatchExecutor` (backed by exponential backoff with jitter).
* **Shared-Dependency Deployment Topology:** Centralizes third-party JAR dependencies in `../dependencies/` and generates structured YAML execution receipts (`exchange/result.yaml`).

---

## 📂 Project Structure & Component Responsibilities

The project is structured under `LangChain4j_StEntityResolution/` with configuration templates, external rule dictionaries, exchange status files, runtime discovery logs, core Java source code, and resources:

* **`config/`**: Contains `properties.yaml.dist` (incremental/full source views, DB retry budgets, Ollama parameters), `Hibernate.cfg.xml.dist` (MS SQL Server connection with HikariCP and P6Spy), `unit-rules.yml` (canonical measurement units, stems, and aliases), and `container-rules.yml` (packaging/container stemming and alias rules).
* **`exchange/`**: Features `result.yaml` for execution status receipts used by external orchestrators (Airflow / Control-M).
* **`logs/`**: Stores application and SQL telemetry logs (`commons-log.log`, `p6spy.log`, `unknown-units.log`) and frequency-sorted YAML candidate templates (`unit-rules-candidates.yml`, `container-rules-candidates.yml`) generated for manual review.
* **`src/main/java/by/beloil/ai/mdm/`**: 
  * `config/`: Jackson-mapped configuration models (`AppConfig.java`, `UnitRulesConfig.java`, `ContainerRulesConfig.java`) and Google Guice 7 dependency injection bindings (`AIProxyModule.java`).
  * `hibernate/`: Transactional session management, JDBC batching, and monotonic-clock exponential backoff (`HibernateBatchExecutor.java`).
  * `model/`: Domain models and enums including `DictionaryStatus` (quarantine/approval lifecycle), `UnitGroup`, `UnitNormalizationResult`, `VerificationVerdict`, JPA entities (`UnitDictionaryEntity`, `GoodsSpaceTypeEntity`), and composite keys (`GoodsSpaceTypePK`).
  * `repository/`: SQL delta lookup (`LEFT JOIN`), dictionary loading, and SAP BW `YYYYMMDD` date parsing (`MdmUnitRepository.java`).
  * `service/`: Core business logic containing LangChain4j declarative AI services (`UnitNormalizerAgent.java`, `UnitVerifierAgent.java`), composite regex guardrails (`NumericGuardrail.java`), multi-stage validation (`MappingValidationService.java`), unrecognized token tracking (`UnknownRulesCollector.java`), and the 4-step orchestrator (`EntityResolutionPipeline.java`).
  * Root launcher: `MainLauncher.java` for CLI bootstrap (`fsv` flag support), explicit JVM termination, and YAML receipt generation.
* **`src/test/java/by/beloil/ai/mdm/service/`**: JUnit 5 and Mockito tests verifying validation rules (`NumericGuardrailTest.java`) and the resolution pipeline (`EntityResolutionPipelineTest.java`).
* **`src/main/resources/`**: Log4j2 configuration (`Log4j2.xml`) and P6Spy SQL mutation filter (`spy.properties`).
* **`pom.xml`**: Maven build configuration with external `../dependencies/` runtime packaging.

```text
LangChain4j_StEntityResolution/
├── config/               # External configuration files & rule dictionaries
├── exchange/             # Execution status receipts
├── logs/                 # Runtime logs & YAML rule candidates
├── src/
│   ├── main/
│   │   └── java/by/beloil/ai/mdm/   # The main application code and services
│   └── test/
│       └── java/by/beloil/ai/mdm/service/
│           ├── EntityResolutionPipelineTest.java
│           ├── MappingValidationServiceTest.java
│           └── NumericGuardrailTest.java
└── pom.xml               # Maven build descriptor
```

## 🛠 Tech Stack

* **Core & DI:** Java 17+ *(required by LangChain4j 1.x, Google Guice 7, Hibernate 6+, immutable `record` schemas for structured LLM outputs, and LTS G1GC memory efficiency)*, Google Guice 7, Lombok
* **AI & Inference:** LangChain4j (`1.0.0-beta2`), Ollama (`qwen2.5:7b`, JSON Schema Structured Outputs, LLM-as-a-Judge)
* **Validation & NLP Metrics:** Apache Commons Text (`JaroWinklerSimilarity`, `LevenshteinDistance`), Regex Composite & YAML-Driven Guardrails
* **Persistence & Pooling:** Hibernate ORM 6, HikariCP, MS SQL Server JDBC, P6Spy
* **Serialization & Logging:** Jackson YAML, Log4j2 / SLF4J
* **Testing:** JUnit 5 (Jupiter), Mockito

---

## 🚀 Setup & Execution

### 🛠️ Prerequisites
* **Java:** JDK 17 or higher *(required by LangChain4j 1.x, Google Guice 7, Hibernate 6+, immutable `record` schemas for structured LLM outputs, and LTS G1GC memory efficiency)*
* **AI Inference Engine:** Ollama running locally or on an internal node with the target model pulled (`ollama pull qwen2.5:7b`)
* **Database:** MS SQL Server
* **Build System:** Apache Maven 3.8+


### 2. Configuration

Copy the `.dist` templates in `config/` and remove the `.dist` extension:

- `config/Hibernate.cfg.xml` — configure MS SQL Server host, credentials, and SSL parameters.
- `config/properties.yaml` — specify the source view (`GoodsWholesale_CHNG_DirtyST`), Ollama URL, `num_ctx`, and `batch_size`.

Review or extend the pre-configured normalization dictionaries in `config/` (no `.dist` copying required):

- `config/unit-rules.yml` — defines canonical measurement units, word stems, and exact aliases (e.g., `"м3"`, `"шт"`, `"кг"`, `"л"`).
- `config/container-rules.yml` — defines canonical packaging and container types, stems, and abbreviations (e.g., `"канистра"`, `"бочка"`, `"комплект"`).

## 🧪 Testing

The project relies on **JUnit 5** and **Mockito** for testing core components, including `NumericGuardrailTest`, `MappingValidationServiceTest`, and `EntityResolutionPipelineTest`.

* **`NumericGuardrailTest`**: Tests structural signature enforcement (separating `"канистра 18 л"` from `"канистра 18 л + смазка"`), unit collapsing (`"1 шт"` → `"шт"`), preservation of trailing modifiers (`"+ смазка"`), and compound expression normalization (`"канистра 15 л и смазка 200г"` → `"канистра 15 л и смазка 200 г"`) in `NumericGuardrail`.
** **`MappingValidationServiceTest`**: Verifies multi-stage validation heuristics in `MappingValidationService`, including Cyrillic enforcement (quarantining `"паrа (2 шт)"`), numeric and scale multiplier isolation (blocking `"канистра 20 л"` → `"канистра 10 л"` and `"тыс. шт."` → `"шт"`), single-letter unit protection (preventing `"лист"` → `"л"`), and Jaro-Winkler similarity thresholds (`>= 0.72`, allowing `"боччка 200лит"` → `"бочка 200 л"` while quarantining `"фляга 20 литров"` → `"бочка 20 л"`).
* **`EntityResolutionPipelineTest`**: Verifies the end-to-end resolution workflow in `EntityResolutionPipeline`, including dictionary deduplication (skipping `"шт."`), dynamic prompt context filtering (retaining `"бочка 175 л"` while excluding `"ведро 10 л"`), LLM-as-a-Judge routing for valid normalizations (`"боччка 200лит"` → `"бочка 200 л"`), guardrail reversion of unsafe substitutions (`"емкость 50 л"` and `"лист"`), and quarantine classification for incomplete units (`"бочка 175"`).

Run tests via Maven:
```bash
mvn test
```

### 3. Build & Run

1. **Start the local inference engine and ensure the model is loaded:**
   ```bash
   ollama serve
   ollama run qwen2.5:7b
   ```
   *(If Ollama is already running as a background service, ensure the model is pulled via `ollama pull qwen2.5:7b` before starting the worker).*

2. **Package and execute the application** *(dependencies are automatically copied to `../dependencies/` and the executable JAR is placed in the project root)*:
   ```bash
   mvn clean package
   java -jar LangChain4j_StEntityResolution.jar
   ```

3. **Historical Backfill Mode (`fsv`):**
   To run normalization against the full historical staging view (`full_source_view` defined in `properties.yaml`), pass the `fsv` (*Full Staging View*) CLI argument:
   ```bash
   java -jar LangChain4j_StEntityResolution.jar fsv
   ```

### 4. Execution Receipt (`exchange/result.yaml`)
Upon completion, the worker emits a structured status report for job schedulers:
```yaml
status: "SUCCESS"
timestamp: "2026-11-25T16:30:00"
records_upserted: 142
duration_ms: 18450
```
### 5. Unknown Rules Discovery (`logs/`)

When the guardrail encounters unrecognized measurement units or potential packaging/container tokens during normalization, `UnknownRulesCollector` logs new discoveries in real time to **`logs/unknown-units.log`** and exports frequency-sorted YAML templates upon completion:

- **`logs/unit-rules-candidates.yml`** — candidate rules ready for review and insertion into `config/unit-rules.yml`.
- **`logs/container-rules-candidates.yml`** — candidate rules ready for review and insertion into `config/container-rules.yml`.

**Example (`logs/container-rules-candidates.yml`):**

```yaml
# Auto-generated candidates for containerRules (sorted by frequency)
# Review each entry, fill in 'canonical' and 'stem' if valid, and copy into config
containerRules:
  # Frequency: 1 | Sample: "тысяча штук"
  - canonical: "тысяча"
    stem: "тысяча"
    aliases: ["тысяча"]

  # Frequency: 1 | Sample: "пара (2 шт)"
  - canonical: "пара"
    stem: "пара"
    aliases: ["пара"]
```

**Example (`logs/unit-rules-candidates.yml`):**

```yaml
# Auto-generated candidates for unitRules (sorted by frequency)
# Review each entry, fill in 'canonical' and 'stem' if valid, and copy into config
unitRules:
  # Frequency: 42 | Sample: "труба пнд 100 пог м"
  - canonical: "пог м"
    stem: "пог м"
    aliases: ["пог м"]
```

