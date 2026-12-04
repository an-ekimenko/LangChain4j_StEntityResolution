# LangChain4j_StEntityResolution

**An enterprise-grade, deterministic-guarded AI integration service for automated Master Data Management (MDM) entity resolution, powered by Java 17, LangChain4j, local LLM inference (Ollama), and Google Guice 7.**

The service resolves and normalizes unstandardized units of measurement coming from volatile 1C ERP staging layers into canonical MDM standards for **SAP BW/4HANA** analytics, utilizing incremental dictionary caching, structured JSON outputs (`qwen2.5:7b`), and a non-destructive delta-override pattern.

---

## 🎯 Business Context & Data Flow Architecture

### The Problem
Legacy ERP systems (1C) periodically overwrite staging tables (`GoodsWholesale` and `SpaceType`) every few hours, wiping out any manual or script-based fixes. Meanwhile, unstandardized text variants (`"к-т"`, `"туб. 15 мл"`, `"т.штук"`, `"пг/метр"`, `"кан. 4,5 л"`, `"бочк. 200л"`) fragment analytical reporting in **SAP BW/4HANA**.

### The Solution: Non-Destructive Enrichment Layer

Instead of mutating volatile staging tables, this service maintains a lightweight **exception-only override table** (`GoodsWholesale_AISpaceType`) backed by a moderated **AI knowledge cache** (`MDM_Unit_Dictionary`):

```text
[1C ERP (3h Full Overwrite)]
       │
       ▼
[Staging Views: GoodsWholesale_CHNG_DirtyST / GoodsWholesale_DirtyST]
       │
       ├──► (1) Extract DISTINCT st_Name ──► Filter out known keys from [MDM_Unit_Dictionary]
       │                                            │
       │                                     [Only New Variants]
       │                                            ▼
       │                             [LangChain4j + Ollama (qwen2.5:7b)]
       │                                            │ (Structured JSON)
       │                                            ▼
       │                                   [NumericGuardrail] ──► YAML Rules + Levenshtein/Jaro-Winkler Audit
       │                                      │            │
       │                        (Unknowns) ◄──┘            ▼
       │                             │       [MappingValidationService] ──► YAML Single-Letter Guard + LLM-as-a-Judge
       │                             ▼                     │              │
       │            [logs/*-candidates.yml]     [AUTO_VERIFIED]    [NEEDS_REVIEW]
       │                                               │                  │
       │                                               ▼                  ▼
       │                                    [Active Rules in MDM_Unit_Dictionary] (Quarantined until manual approval)
       │
       └──► (2) Delta Lookup (LEFT JOIN) ──► Identify rows where st_Name != Active CanonicalName
                                                    │
                                                    ▼
                                     [GoodsWholesale_AISpaceType] (Stores ONLY exceptions: UIDDocument, Line, SpaceType, DateStart)
                                                    │
                                                    ▼
[Final Views: GoodsWholesale / GoodsWholesale_CHNG] (LEFT JOIN + ISNULL(st.SpaceType, ws.st_Name))
       │
       ▼
[SAP BW/4HANA DTP Processes]
```

### Core Storage Entities
* **`MDM_Unit_Dictionary`:** Caches normalization rules to minimize LLM inference calls.

---

## 🛡️ Key Engineering Features

* **Incremental Dictionary Caching & Governance Lifecycle (`MDM_Unit_Dictionary`):** Deduplicates units before LLM inference and manages mappings through a 4-state `DictionaryStatus` lifecycle with `ValidationReason` audit logs: active normalization states (`AUTO_VERIFIED`, manually `APPROVED`), a quarantine state (`NEEDS_REVIEW`), and excluded mappings (`REJECTED`).
* **Deterministic Composite Guardrails & Externalized Rules (`NumericGuardrail`):**
  - **External YAML Rule Engines:** Moves measurement unit and container dictionaries to `config/unit-rules.yml` and `config/container-rules.yml` for updates without recompilation.
  - **Composite Signature & Canonical Enforcement:** Uses structural signatures (`[scale_multiplier]:[container_anchor]:[standalone_unit]#[number:normalized_unit]`) to prevent collisions and enforce canonical names for standalone tokens and compound expressions.
  - **Typo-Tolerant Container Matching:** Combines Levenshtein edit distance (e.g., `"канстра"` &rarr; `"канистра"`) and a Jaro-Winkler similarity threshold (`>= 0.90` for words &ge; 5 chars, e.g., `"боччка"` &rarr; `"бочка"`) to repair misspelled packaging tokens while preventing false positives on short words.
  - **Automated Rule Discovery (`UnknownRulesCollector`):** Tracks unrecognized measurement units and container tokens in real time (`logs/unknown-units.log`) and generates frequency-ranked YAML templates (`logs/unit-rules-candidates.yml` and `logs/container-rules-candidates.yml`) formatted for direct insertion into production configs.
* **Multi-Stage Mapping Verification (`MappingValidationService`):**
  - **Config-Driven Canonical, Numeric & Single-Letter Protection:** Loads the full unit and container registries (`standardShortUnits`) from `config/unit-rules.yml` and `config/container-rules.yml`, automatically filtering single-character unit rules (`canonical.length() == 1`) from `unit-rules.yml` into a strict whitelist (`singleLetterUnitRules`). Preserves scale multipliers (`тыс`, `млн`, `млрд`) and exact numeric quantities (blocking drops like `"штука 180 грамм"` &rarr; `"шт"`), while preventing unverified collapses of full words into single-letter units (e.g., `"лист"` &rarr; `"л"`) via stem and alias checks.
  - **Lexical & Script Auditing:** Prevents unauthorized Latin-Cyrillic substitution (`"компл"` ≠ `"comp"`) and scores string similarity via `JaroWinklerSimilarity`.
  - **LLM-as-a-Judge (`UnitVerifierAgent`):** Executes secondary AI checks on non-trivial substitutions (`DirtyName != CanonicalName`) to confirm semantic, dimensional, and packaging equivalence (e.g., approving `"погонный метр"` &rarr; `"м"` and `"туб 400 гр"` &rarr; `"туб 400 г"`, while rejecting `"туб 400 мл"` &rarr; `"туб 400 г"` or `"канистра 20 л"` &rarr; `"бочка 20 л"`).
* **CPU-Optimized Inference & Resilient Batch Checkpointing:** Uses native Ollama JSON mode (`.format("json")`, `temperature = 0.0`), dynamic context filtering (`relevantCanonicals`), and small LLM inference batches (`batch_size: 5`). To prevent data loss on unexpected failures, normalized mappings are physically persisted into `MDM_Unit_Dictionary` in incremental checkpoints of 50 records via `HibernateBatchExecutor` (backed by exponential backoff with jitter).
* **Shared-Dependency Deployment Topology:** Offloads third-party JARs to `../dependencies/` and generates YAML execution receipts (`exchange/result.yaml`).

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
* **`src/main/resources/`**: Log4j2 configuration (`Log4j2.xml`) and P6Spy SQL mutation filter (`spy.properties`).
* **`pom.xml`**: Maven build configuration with external `../dependencies/` runtime packaging.

```text
LangChain4j_StEntityResolution/
├── config/                    # External configuration files & rule dictionaries (properties.yaml, Hibernate MS SQL, unit-rules.yml, container-rules.yml)
├── exchange/                  # Execution status receipts for external schedulers (result.yaml)
├── logs/                      # Runtime logs (commons.log, p6spy.log, unknown-units.log) & YAML rule candidates
├── src/main/
│   ├── java/by/beloil/ai/mdm/
│   │   ├── config/            # Configuration models and DI bindings (Google Guice)
│   │   ├── hibernate/         # Session manager, batching, and Exponential Backoff retries
│   │   ├── model/             # JPA entities, enums, and DTOs (including LangChain4j JSON schemas)
│   │   ├── repository/        # Native SQL delta queries and SAP BW date parsing
│   │   ├── service/           # AI agents, entity resolution pipeline, guardrails, unknown rules collector, and LLM-as-a-Judge
│   │   └── MainLauncher.java  # CLI application entry point
│   └── resources/             # Logging and SQL telemetry configurations (Log4j2, P6Spy)
└── pom.xml                    # Maven build descriptor
```

## 🛠 Tech Stack

* **Core & DI:** Java 17+ *(required by LangChain4j 1.x, Google Guice 7, Hibernate 6+, immutable `record` schemas for structured LLM outputs, and LTS G1GC memory efficiency)*, Google Guice 7, Lombok
* **AI & Inference:** LangChain4j (`1.0.0-beta2`), Ollama (`qwen2.5:7b`, JSON Schema Structured Outputs, LLM-as-a-Judge)
* **Validation & NLP Metrics:** Apache Commons Text (`JaroWinklerSimilarity`, `LevenshteinDistance`), Regex Composite & YAML-Driven Guardrails
* **Persistence & Pooling:** Hibernate ORM 6, HikariCP, MS SQL Server JDBC, P6Spy
* **Serialization & Logging:** Jackson YAML, Log4j2 / SLF4J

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

