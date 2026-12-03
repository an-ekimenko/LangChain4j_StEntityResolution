package by.beloil.ai.mdm.service;

import com.google.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe collector that tracks unrecognized measurement units and packaging/container tokens
 * encountered during normalization, exporting them as ready-to-review YAML templates.
 */
@Slf4j
@Singleton
public class UnknownRulesCollector {

    // Dedicated logger routed to a separate discovery log file to avoid cluttering main application logs
    private static final Logger DISCOVERY_LOG = LoggerFactory.getLogger("UNKNOWN_UNITS_DISCOVERY");

    /**
     * Aggregated statistics for an unrecognized token, including its occurrence count and first sample raw input.
     * For example: CandidateStat("пог м", 42, "труба пнд 100 пог м")
     */
    public record CandidateStat(String token, long count, String sampleInput) {}

    /**
     * Thread-safe session tracker for a specific token category ("unit" or "container").
     */
    private static final class TokenTracker {
        private final String category;
        private final ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> samples = new ConcurrentHashMap<>();

        TokenTracker(String category) {
            this.category = category;
        }

        // For example: record("пог м", "труба пнд 100 пог м")
        void record(String token, String sourceText) {
            counts.computeIfAbsent(token, k -> new LongAdder()).increment();
            if (samples.putIfAbsent(token, sourceText) == null) {
                // Log only the first time this unknown token is encountered in the current session
                DISCOVERY_LOG.info("New unknown {} candidate: '{}' (sample: '{}')", category, token, sourceText);
            }
        }

        /**
         * Returns all recorded unknown tokens for this category sorted by occurrence frequency descending.
         * For example:
         *  - CandidateStat("пог м", 42, "труба пнд 100 пог м")
         *  - CandidateStat("бух", 15, "кабель ввг 3х2.5 бух")
         */
        List<CandidateStat> getSortedStats() {
            return counts.entrySet().stream()
                    .map(e -> new CandidateStat(
                            e.getKey(),
                            e.getValue().sum(),
                            samples.getOrDefault(e.getKey(), "")
                    ))
                    .sorted(Comparator.comparingLong(CandidateStat::count).reversed())
                    .toList();
        }
    }

    /*
     * Session trackers for unrecognized tokens (collected for YAML rule template export):
     * - unitTracker: unrecognized measurement units (e.g., "пог м", "этажей")
     * - containerTracker: unrecognized container/packaging units (e.g., "туба", "бочка")
     */
    private final TokenTracker unitTracker = new TokenTracker("unit");
    private final TokenTracker containerTracker = new TokenTracker("container");

    /**
     * Records an unrecognized measurement unit token (e.g., from a "number + unit" pattern).
     * For example: recordUnknownUnit("пог м", "труба пнд 100 пог м")
     */
    public void recordUnknownUnit(String cleanUnit, String sourceText) {
        unitTracker.record(cleanUnit, sourceText);
    }

    /**
     * Records an unrecognized word token as a potential packaging/container anchor.
     * For example: recordUnknownContainer("флакон", "фл. 1000 мл")
     */
    public void recordUnknownContainer(String word, String sourceText) {
        containerTracker.record(word, sourceText);
    }

    /**
     * Exports both unit and container candidate templates into the specified directory.
     * Generates {@code unit-rules-candidates.yml} and {@code container-rules-candidates.yml}.
     */
    public void exportAllTemplates(Path logDir) {
        exportToYaml(unitTracker, "unitRules", logDir.resolve("unit-rules-candidates.yml"));
        exportToYaml(containerTracker, "containerRules", logDir.resolve("container-rules-candidates.yml"));
    }

    /**
     * Formats collected stats for a single category into a YAML rule template and writes it to disk.
     * Example output block:
     * <pre>
     *   # Frequency: 42 | Sample: "труба пнд 100 пог м"
     *   - canonical: "пог м"
     *     stem: "пог м"
     *     aliases: ["пог м"]
     * </pre>
     */
    private void exportToYaml(TokenTracker tracker, String rootKey, Path outputPath) {
        List<CandidateStat> stats = tracker.getSortedStats();
        if (stats.isEmpty()) {
            log.info("No unknown candidates discovered for '{}'; skipping YAML template export.", rootKey);
            return;
        }

        StringBuilder yaml = new StringBuilder();
        yaml.append("# Auto-generated candidates for ").append(rootKey).append(" (sorted by frequency)\n");
        yaml.append("# Review each entry, fill in 'canonical' and 'stem' if valid, and copy into config\n");
        yaml.append(rootKey).append(":\n");

        for (CandidateStat stat : stats) {
            // Escape quotes and newlines so raw input strings do not break generated YAML syntax
            String escapedToken = stat.token().replace("\"", "\\\"");
            String escapedSample = stat.sampleInput()
                    .replace("\n", " ")
                    .replace("\r", " ")
                    .replace("\"", "'");

            yaml.append(String.format("  # Frequency: %d | Sample: \"%s\"%n", stat.count(), escapedSample));
            yaml.append(String.format("  - canonical: \"%s\"%n", escapedToken));
            yaml.append(String.format("    stem: \"%s\"%n", escapedToken));
            yaml.append(String.format("    aliases: [\"%s\"]%n%n", escapedToken));
        }

        try {
            if (outputPath.getParent() != null) {
                Files.createDirectories(outputPath.getParent());
            }
            Files.writeString(outputPath, yaml.toString(), StandardCharsets.UTF_8);
            log.info("Exported {} candidates for '{}' to {}", stats.size(), rootKey, outputPath.toAbsolutePath());
        } catch (IOException e) {
            log.error("Failed to export candidates for '{}' to {}", rootKey, outputPath, e);
        }
    }
}


