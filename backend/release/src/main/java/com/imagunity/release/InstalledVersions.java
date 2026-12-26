package com.imagunity.release;

import com.imagunity.crypto.SignedDocument;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Versions installées de la box, une par dossier {@code versions/<n°>/} : le manifeste signé et son artefact. Rien n'y
 * entre sans avoir été vérifié, et une version y apparaît d'un coup (dossier renommé).
 */
final class InstalledVersions {

    /** Nom du manifeste signé, dans le dossier d'une version. */
    static final String MANIFEST = "manifeste.json";
    /** Début du nom d'un dossier de préparation. */
    static final String STAGING = ".installation-";

    private final Path versions;
    private final ReleaseVerifier verifier;
    private final DurableFiles.Flusher flusher;

    /**
     * @param dir dossier des mises à jour, qui contient {@code versions/}
     */
    InstalledVersions(Path dir, ReleaseVerifier verifier, DurableFiles.Flusher flusher) {
        this.versions = dir.resolve("versions");
        this.verifier = verifier;
        this.flusher = flusher;
    }

    /** Vérifie, puis installe d'un coup une version et son artefact (copié). */
    void install(SignedDocument document, Path artifact) throws IOException {
        ReleaseManifest manifest = verifier.verify(document, artifact);
        Files.createDirectories(versions);
        Path target = versions.resolve(Long.toString(manifest.sequence()));
        if (Files.exists(target)) {
            throw new ReleaseException("Version n° " + manifest.sequence() + " déjà installée");
        }
        // Dossier de préparation propre à cette installation : deux installations simultanées de la même version
        // (choix au démarrage et mise à jour de la nuit) ne se mélangent pas ; la première arrivée l'emporte.
        Path staging = Files.createTempDirectory(versions, STAGING + manifest.sequence() + "-");
        try {
            readableByTheBox(staging);
            Files.copy(artifact, staging.resolve(manifest.artifact().name()));
            Files.writeString(staging.resolve(MANIFEST), document.toJson(), StandardCharsets.UTF_8);
            // Revérifie la copie : c'est elle qui sera exécutée.
            verifier.verify(document, staging.resolve(manifest.artifact().name()));
            // Sur le disque avant d'être installée, et avant que la pièce déposée soit supprimée : une coupure de
            // courant ne laisse pas une version vide sous son numéro.
            flusher.force(staging.resolve(manifest.artifact().name()));
            flusher.force(staging.resolve(MANIFEST));
            flusher.force(staging);
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException | DirectoryNotEmptyException e) {
                throw new ReleaseException("Version n° " + manifest.sequence() + " déjà installée");
            }
            DurableFiles.forceDirectories(versions, versions.getParent(), flusher);
        } finally {
            delete(staging);
        }
    }

    /**
     * Un dossier temporaire est fermé aux autres comptes. Sous systemd, la box tourne sous un autre compte que le
     * lanceur : sans ces droits, elle ne pourrait pas lire la version installée, et ne démarrerait pas.
     */
    private static void readableByTheBox(Path folder) throws IOException {
        if (Files.getFileStore(folder).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** Numéro d'une version, d'après son dossier. */
    static long sequence(Path version) {
        return Long.parseLong(version.getFileName().toString());
    }

    /** Dossiers des versions installées. */
    List<Path> all() throws IOException {
        if (!Files.isDirectory(versions)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(versions)) {
            return dirs.filter(Files::isDirectory).filter(p -> p.getFileName().toString().matches("[1-9][0-9]{0,17}"))
                    .sorted().toList();
        }
    }

    /** Supprime un dossier et son contenu, s'il existe. */
    static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
