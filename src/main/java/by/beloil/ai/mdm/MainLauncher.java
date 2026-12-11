package by.beloil.ai.mdm;

import by.beloil.ai.mdm.config.AIProxyModule;
import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.config.AppPathResolver;
import by.beloil.ai.mdm.service.EntityResolutionPipeline;
import by.beloil.ai.mdm.service.UnknownRulesCollector;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.Guice;
import com.google.inject.Injector;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.SessionFactory;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Application entry point responsible for bootstrapping the Guice dependency injection container,
 * running the MDM {@link EntityResolutionPipeline}, managing Hibernate resource cleanup,
 * and writing a YAML execution receipt for external orchestrators.
 */
@Slf4j
public class MainLauncher {

    /**
     * Launches the unit of measurement entity resolution batch job.
     *
     * @param args optional command-line arguments; pass {@code fsv} as {@code args[0]} to process
     *             the full historical source view instead of the default incremental delta view
     */
    public static void main(String[] args) {
        long startTime = System.currentTimeMillis();
        SessionFactory sessionFactory = null;
        UnknownRulesCollector rulesCollector = null;
        int processedCount = 0;
        String status = "SUCCESS";
        String errorMessage = null;

        try {
            Injector injector = Guice.createInjector(new AIProxyModule());
            AppConfig config = injector.getInstance(AppConfig.class);
            sessionFactory = injector.getInstance(SessionFactory.class);
            rulesCollector = injector.getInstance(UnknownRulesCollector.class);
            EntityResolutionPipeline pipeline = injector.getInstance(EntityResolutionPipeline.class);

            // Resolve the target database view based on the optional 'fsv' (full source view) CLI flag
            String targetView;
            if (args.length > 0 && args[0] != null && "fsv".equalsIgnoreCase(args[0].trim())) {
                targetView = config.getSpaceType().getFullSourceView();
                log.info("Full historical load mode (fsv) activated. Target view: {}", targetView);
            } else {
                targetView = config.getSpaceType().getSourceView();
                log.info("Standard incremental mode activated. Target view: {}", targetView);
            }

            log.info("Starting LangChain4j_StEntityResolution for view: {}", targetView);
            processedCount = pipeline.execute(targetView);

        } catch (Exception e) {
            status = "FAILED";
            errorMessage = e.getMessage();
            log.error("Critical error during Entity Resolution execution", e);
        } finally {
            if (rulesCollector != null) {
                String logDir = System.getProperty("log.dir", "logs");
                /* Dump collected unknown unit and container candidates sorted by frequency
                 * into ready-to-review YAML templates (unit-rules-candidates.yml, container-rules-candidates.yml).
                 */
                rulesCollector.exportAllTemplates(Path.of(logDir));
            }
            if (sessionFactory != null && !sessionFactory.isClosed()) {
                sessionFactory.close();
            }
            writeExecutionReceipt(status, processedCount, System.currentTimeMillis() - startTime, errorMessage);
        }

        if ("FAILED".equals(status)) {
            System.exit(1);
        } else {
            System.exit(0);
        }
    }

    /**
     * Writes a YAML execution receipt ({@code exchange/result.yaml}) summarizing the pipeline run.
     * <p>
     * Creates the {@code exchange} directory relative to the application root if it does not exist,
     * and records the status, timestamp, affected record count, execution duration, and an optional error message.
     *
     * @param status         the final execution status (e.g., {@code "SUCCESS"} or {@code "ERROR"})
     * @param recordsUpdated the number of records upserted during execution
     * @param durationMs     total execution duration in milliseconds
     * @param error          error details if the run failed, or {@code null} when successful
     */
    private static void writeExecutionReceipt(String status, int recordsUpdated, long durationMs, String error) {
        try {
            Path exchangeDirPath = AppPathResolver.resolve("exchange");
            Files.createDirectories(exchangeDirPath);

            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("status", status);
            receipt.put("timestamp", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            receipt.put("records_upserted", recordsUpdated);
            receipt.put("duration_ms", durationMs);
            if (error != null) {
                receipt.put("error", error);
            }

            ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
            yamlMapper.writeValue(exchangeDirPath.resolve("result.yaml").toFile(), receipt);
        } catch (Exception e) {
            log.error("Failed to write execution receipt file exchange/result.yaml", e);
        }
    }

}
