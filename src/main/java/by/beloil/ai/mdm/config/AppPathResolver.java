package by.beloil.ai.mdm.config;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Utility class for resolving file paths relative to the application's execution root.
 * <p>
 * Provides consistent path resolution across both packaged JAR deployments and local IDE runs.
 */
public final class AppPathResolver {

    /**
     * Prevents instantiation of this utility class.
     */
    private AppPathResolver() {}

    /**
     * Resolves a path relative to the application's execution root directory.
     * <p>
     * When running from a packaged JAR, resolves relative to the JAR's parent directory.
     * When running from an IDE (e.g., {@code target/classes}), falls back to the current working directory.
     *
     * @param relativePath the relative path to resolve (e.g., {@code "config/system.properties"})
     * @return the resolved {@link Path}, or the unadjusted relative path if location lookup fails
     */
    public static Path resolve(String relativePath) {
        try {
            Path codeSource = Path.of(AppPathResolver.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            // Use the parent directory if running from a .jar; otherwise use the current working directory (e.g., IDE target/classes)
            Path baseDir = Files.isRegularFile(codeSource)
                    ? codeSource.getParent()
                    : Path.of("").toAbsolutePath();
            return baseDir.resolve(relativePath);
        } catch (Exception e) {
            return Path.of(relativePath);
        }
    }
}
