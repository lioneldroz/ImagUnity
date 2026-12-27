package com.imagunity.config.directory;

import com.imagunity.crypto.Json;
import com.imagunity.crypto.TrustException;
import com.imagunity.directory.LauncherState;
import com.imagunity.directory.SoftwareState;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

/**
 * Logiciel de la box, pour ses comptes rendus : sa version, d'après le lanceur qui l'a démarrée (sans lui, en
 * développement, version du jar, non vérifiée), et le lanceur lui-même.
 *
 * <p>Le lanceur est relu à chaque compte rendu : il est confirmé, ou écarté, après le démarrage de la box.
 */
final class SoftwareReader implements Supplier<SoftwareState> {

    private static final Logger LOG = LoggerFactory.getLogger(SoftwareReader.class);
    /** Plus long fichier lu : il vient d'un autre compte. */
    private static final int MAX = 64 * 1024;

    private final SoftwareState box;
    private final Path launcher;

    SoftwareReader(Environment environment) {
        long sequence = environment.getProperty("imagunity.release.sequence", Long.class, 0L);
        String jar = SoftwareReader.class.getPackage().getImplementationVersion();
        String version = sequence > 0 ? environment.getProperty("imagunity.release.version") : jar == null ? "dev" : jar;
        this.box = new SoftwareState(version, sequence, environment.getProperty("imagunity.release.rejected-version"),
                environment.getProperty("imagunity.release.rejected-sequence", Long.class, 0L));
        String releases = environment.getProperty("imagunity.release.dir"); // IMAGUNITY_RELEASE_DIR
        this.launcher = releases == null || releases.isBlank() ? null : Path.of(releases, "lanceur", "en-place.json");
    }

    @Override
    public SoftwareState get() {
        return box.withLauncher(launcher());
    }

    /** {@code null} sans fichier (Docker, vérification désactivée), ou s'il est illisible : le compte rendu part. */
    private LauncherState launcher() {
        if (launcher == null) {
            return null;
        }
        try (InputStream in = Files.newInputStream(launcher)) {
            return Json.read(new String(in.readNBytes(MAX), StandardCharsets.UTF_8), LauncherState.class,
                    "État du lanceur");
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException | TrustException e) {
            LOG.debug("État du lanceur illisible : {}", e.getMessage());
            return null;
        }
    }
}
