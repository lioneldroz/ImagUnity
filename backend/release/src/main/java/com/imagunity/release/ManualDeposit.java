package com.imagunity.release;

import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Dépôt manuel, pour une box sans accès sortant : l'exploitant y copie {@code <artefact>} et
 * {@code <artefact>.manifeste.json}. Une version valide est installée ; une version refusée est rangée dans
 * {@code refusees/}, pour examen ; une version encore incomplète (copie en cours) reste en place.
 *
 * <p>Une copie en cours n'est pas toujours plus courte que l'original : certains outils donnent au fichier sa taille
 * finale dès le début. Un contenu incorrect n'est donc refusé qu'une fois les fichiers inchangés depuis {@link #STILL}.
 *
 * <p>Déposer une version que la box avait écartée après un essai manqué demande un nouvel essai : la cause a pu être
 * corrigée sur place (disque plein, par exemple).
 */
final class ManualDeposit {

    /** Sans changement depuis ce délai, une copie est finie, ou abandonnée. */
    static final Duration STILL = Duration.ofMinutes(10);

    private final Path depot;
    private final ReleaseVerifier verifier;
    private final InstalledVersions versions;
    private final RejectedVersions rejected;
    private final Clock clock;
    private final Consumer<String> log;

    ManualDeposit(Path depot, ReleaseVerifier verifier, InstalledVersions versions,
                  RejectedVersions rejected, Clock clock, Consumer<String> log) {
        this.depot = depot;
        this.verifier = verifier;
        this.versions = versions;
        this.rejected = rejected;
        this.clock = clock;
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
            SignedDocument document;
            try {
                document = SignedDocument.fromJson(Files.readString(manifestFile, StandardCharsets.UTF_8));
            } catch (CharacterCodingException | TrustException e) {
                if (justChanged(manifestFile)) {
                    left(name, "manifeste encore illisible");
                    return;
                }
                throw e;
            }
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
            try {
                versions.install(document, artifact);
            } catch (ReleaseVerifier.DifferentContentException e) {
                if (justChanged(artifact) || justChanged(manifestFile)) {
                    left(name, "contenu encore différent de la version signée");
                    return;
                }
                throw e;
            }
            if (rejected.remove(manifest.sequence())) {
                log.accept("Version " + manifest.label() + " écartée auparavant : nouvel essai demandé par ce dépôt");
            }
            Files.delete(manifestFile);
            Files.delete(artifact);
            log.accept("Version " + manifest.label() + " déposée : installée");
        } catch (ReleaseException | TrustException | IOException | IllegalArgumentException e) {
            log.accept("Version déposée refusée (" + name + ") : " + e.getMessage());
            setAside(manifestFile, artifact);
        }
    }

    private void left(String name, String reason) {
        log.accept("Version déposée incomplète (" + name + "), laissée dans le dépôt : " + reason
                + ", et modifiée il y a moins de " + STILL.toMinutes()
                + " minutes ; copie en cours ? Relue à la prochaine vérification");
    }

    /** Vrai si ce fichier vient d'être modifié, d'après sa date (un peu en avance, elle vient d'une autre horloge). */
    private boolean justChanged(Path file) throws IOException {
        Duration age = Duration.between(Files.getLastModifiedTime(file).toInstant(), clock.instant());
        return age.abs().compareTo(STILL) < 0;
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
