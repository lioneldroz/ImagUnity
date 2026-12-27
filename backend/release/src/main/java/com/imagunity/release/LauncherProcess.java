package com.imagunity.release;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;

/**
 * Exécute un lanceur installé dans son propre processus, avec le même Java, sous le même compte et avec le même
 * environnement ; le lanceur d'origine, lui, est ce programme-ci.
 */
final class LauncherProcess implements Bootstrap.Runner {

    private final ToIntFunction<String[]> original;
    private final String options;

    /**
     * @param original exécute une commande avec le lanceur d'origine
     * @param options  options de la JVM ({@code IMAGUNITY_JAVA_OPTS}), séparées par des espaces ; ou {@code null}
     */
    LauncherProcess(ToIntFunction<String[]> original, String options) {
        this.original = original;
        this.options = options == null ? "" : options.strip();
    }

    @Override
    public int run(LauncherStore.Launcher launcher, Duration limit, String... command) throws IOException {
        if (launcher.original()) {
            return original.applyAsInt(command);
        }
        List<String> line = new ArrayList<>();
        line.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        if (!options.isEmpty()) {
            line.addAll(List.of(options.split("\\s+")));
        }
        line.addAll(List.of("-jar", launcher.jar().toString()));
        line.addAll(List.of(command));
        Process process = new ProcessBuilder(line).inheritIO().start();
        try {
            if (limit == null) {
                return process.waitFor();
            }
            if (process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                return process.exitValue();
            }
            process.destroyForcibly().waitFor();
            return Bootstrap.TIMEOUT;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new ReleaseException("Amorce interrompue", e);
        }
    }
}
