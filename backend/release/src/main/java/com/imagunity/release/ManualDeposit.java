package com.imagunity.release;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Dépôt manuel, pour une box sans accès sortant : l'exploitant y copie {@code <artefact>} et
 * {@code <artefact>.manifeste.json}. Une version valide est installée ; une version refusée est rangée dans
 * {@code refusees/}, pour examen ; une version encore incomplète (copie en cours) reste en place.
 */
final class ManualDeposit {

    private final Path depot;
    private final ReleaseVerifier verifier;
    private final InstalledVersions versions;
    private final Consumer<String> log;

    ManualDeposit(Path depot, ReleaseVerifier verifier, InstalledVersions versions, Consumer<String> log) {
        this.depot = depot;
        this.verifier = verifier;
        this.versions = versions;
        this.log = log;
    }

    /** Installe les versions déposées à la main ; les pièces refusées sont mises de côté. */
    void install() throws IOException {
        if (!Files.isDirectory(depot)) {
            return;
        }
        List<Path> manifests;
        try (Stream<Path> files = Files.list(depot)) {
            manifests = files.filter(p -> p.getFileName().toString().endsWith(ReleaseStore.MANIFEST_SUFFIX))
                    .sorted().toList();
        }
        manifests.forEach(this::install);
    }

    private void install(Path manifestFile) {
        String name = manifestFile.getFileName().toString();
        Path artifact = depot.resolve(name.substring(0, name.length() - ReleaseStore.MANIFEST_SUFFIX.length()));
        try {
            SignedDocument document = SignedDocument.fromJson(Files.readString(manifestFile,
                    StandardCharsets.UTF_8));
            ReleaseManifest manifest = verifier.verifyManifest(document);
            if (!manifest.artifact().name().equals(artifact.getFileName().toString())) {
                throw new ReleaseException("Manifeste d'un autre artefact : " + manifest.artifact().name());
            }
            long present = Files.exists(artifact) ? Files.size(artifact) : 0;
            if (present < manifest.artifact().size()) {
                // Copie en cours, le plus souvent : elle sera reprise à la lecture suivante du dépôt.
                log.accept("Version déposée incomplète (" + name + "), laissée dans le dépôt : " + present
                        + " octets sur " + manifest.artifact().size());
                return;
            }
            versions.install(document, artifact);
            Files.delete(manifestFile);
            Files.delete(artifact);
            log.accept("Version " + manifest.label() + " déposée : installée");
        } catch (ReleaseException | DirectoryException | IOException | IllegalArgumentException e) {
            log.accept("Version déposée refusée (" + name + ") : " + e.getMessage());
            setAside(manifestFile, artifact);
        }
    }

    /**
     * Range une version refusée dans {@code refusees/}. Un échec n'est que signalé : une pièce déposée n'empêche pas
     * la box de démarrer sur la version qu'elle a.
     */
    private void setAside(Path manifestFile, Path artifact) {
        try {
            Path refused = Files.createDirectories(depot.resolve("refusees"));
            // Le manifeste a pu disparaître entre-temps : le choix au démarrage et la mise à jour de la nuit
            // peuvent lire le dépôt ensemble, et l'autre a pu installer puis supprimer la version.
            moveIfPresent(manifestFile, refused.resolve(manifestFile.getFileName()));
            moveIfPresent(artifact, refused.resolve(artifact.getFileName()));
        } catch (IOException e) {
            log.accept("Version déposée non rangée dans refusees (" + manifestFile.getFileName() + ") : " + e);
        }
    }

    private static void moveIfPresent(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (NoSuchFileException e) {
            // déjà pris en charge par l'autre lecture du dépôt
        }
    }
}
