package com.imagunity.domain.storage;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Écritures qui doivent survivre à une coupure de courant : le système garde sinon les données en mémoire plusieurs
 * secondes après l'écriture. À employer avant de supprimer une source, ou d'annoncer à un tiers qu'il peut l'oublier.
 */
public final class DurableFiles {

    /** Force sur le disque un fichier, ou les entrées d'un dossier ; remplaçable dans les tests. */
    @FunctionalInterface
    public interface Flusher {
        void force(Path path) throws IOException;
    }

    private DurableFiles() {
    }

    /**
     * Force sur le disque le contenu d'un fichier déjà écrit, ou les entrées d'un dossier (créations, renommages).
     * Windows ne permet pas d'ouvrir un dossier pour le forcer : il y est ignoré.
     */
    public static void force(Path path) throws IOException {
        boolean directory = Files.isDirectory(path);
        if (directory && File.separatorChar == '\\') {
            return;
        }
        try (FileChannel channel = FileChannel.open(path,
                directory ? StandardOpenOption.READ : StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /**
     * Force les dossiers de {@code from} à son ancêtre {@code top}, compris.
     *
     * @throws IllegalArgumentException si {@code from} n'est pas dans {@code top} : rien ne serait forcé (un chemin
     *                                  relatif et un absolu, par exemple)
     */
    public static void forceDirectories(Path from, Path top, Flusher flusher) throws IOException {
        if (!from.startsWith(top)) {
            throw new IllegalArgumentException("Dossier " + from + " hors de " + top);
        }
        for (Path dir = from; dir != null && dir.startsWith(top); dir = dir.getParent()) {
            flusher.force(dir);
        }
    }
}
