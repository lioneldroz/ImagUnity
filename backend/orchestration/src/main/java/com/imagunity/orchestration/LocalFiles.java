package com.imagunity.orchestration;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** Fichiers de la box : suppressions dont l'échec est seulement journalisé. */
final class LocalFiles {

    private static final System.Logger LOG = System.getLogger(LocalFiles.class.getName());

    private LocalFiles() {
    }

    /** Supprime un fichier, s'il existe. */
    static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Fichier non supprimé : " + file, e);
        }
    }

    /** Supprime un dossier et son contenu, s'il existe. */
    static void deleteTree(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (NoSuchFileException e) {
            // déjà supprimé
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Dossier non supprimé : " + dir, e);
        }
    }
}
