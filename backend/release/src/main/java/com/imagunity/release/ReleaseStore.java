package com.imagunity.release;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.Json;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Versions du logiciel de la box, côté box : versions installées, dépôt manuel, téléchargement, choix au démarrage.
 *
 * <pre>
 * &lt;dossier&gt;/etat.json                       dernière version exécutée (anti-retour en arrière)
 * &lt;dossier&gt;/versions/&lt;n°&gt;/manifeste.json     version installée : manifeste signé
 * &lt;dossier&gt;/versions/&lt;n°&gt;/&lt;artefact&gt;         et son artefact
 * &lt;dossier&gt;/depot/                          dépôt manuel : &lt;artefact&gt; et &lt;artefact&gt;.manifeste.json
 * &lt;dossier&gt;/depot/refusees/                 pièces déposées refusées, gardées pour examen
 * </pre>
 *
 * <p>Rien n'est installé sans avoir été vérifié ; une version est installée d'un coup (dossier renommé). Au démarrage,
 * la version valide de numéro le plus haut est choisie, entre la version livrée avec l'image et les versions installées
 * ; une version de numéro inférieur à la dernière exécutée est refusée.
 */
public final class ReleaseStore {

    /** Suffixe du manifeste signé d'un artefact. */
    public static final String MANIFEST_SUFFIX = ".manifeste.json";

    private final Path dir;
    private final ReleaseVerifier verifier;
    private final Clock clock;
    private final Consumer<String> log;
    private final DurableFiles.Flusher flusher;
    private final InstalledVersions versions;

    /**
     * @param log messages pour l'exploitant
     */
    public ReleaseStore(Path dir, ReleaseVerifier verifier, Clock clock, Consumer<String> log) {
        this(dir, verifier, clock, log, DurableFiles::force);
    }

    ReleaseStore(Path dir, ReleaseVerifier verifier, Clock clock, Consumer<String> log,
                 DurableFiles.Flusher flusher) {
        this.dir = dir;
        this.verifier = verifier;
        this.clock = clock;
        this.log = log;
        this.flusher = flusher;
        this.versions = new InstalledVersions(dir, verifier, flusher);
    }

    /**
     * Dernière version exécutée.
     *
     * @param sequence numéro de version
     * @param version  version affichée
     * @param at       date du premier démarrage sur cette version
     */
    public record Installed(long sequence, String version, Instant at) {
    }

    /**
     * Version retenue pour démarrer.
     *
     * @param manifest manifeste vérifié
     * @param jar      artefact vérifié
     */
    public record Choice(ReleaseManifest manifest, Path jar) {
    }

    private record Candidate(ReleaseManifest manifest, Path jar, String origin) {
    }

    public Optional<Installed> installed() throws IOException {
        Path file = dir.resolve("etat.json");
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        return Optional.of(Json.read(Files.readString(file, StandardCharsets.UTF_8), Installed.class,
                "État des mises à jour"));
    }

    /** Plus haut numéro parmi les versions installées (chacune vérifiée avant son installation), ou 0. */
    public long highestInstalled() throws IOException {
        return versions.highest();
    }

    // --- Arrivée de nouvelles versions ---

    /** Installe les versions déposées à la main dans {@code depot/} ; les pièces refusées sont mises de côté. */
    public void importDepot() throws IOException {
        Path depot = dir.resolve("depot");
        if (!Files.isDirectory(depot)) {
            return;
        }
        List<Path> manifests;
        try (Stream<Path> files = Files.list(depot)) {
            manifests = files.filter(p -> p.getFileName().toString().endsWith(MANIFEST_SUFFIX)).sorted().toList();
        }
        for (Path manifestFile : manifests) {
            String name = manifestFile.getFileName().toString();
            Path artifact = depot.resolve(name.substring(0, name.length() - MANIFEST_SUFFIX.length()));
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
                    continue;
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
    }

    /**
     * Range une version refusée dans {@code refusees/}. Un échec n'est que signalé : une pièce déposée n'empêche pas
     * la box de démarrer sur la version qu'elle a.
     */
    private void setAside(Path manifestFile, Path artifact) {
        try {
            Path refused = Files.createDirectories(manifestFile.resolveSibling("refusees"));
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
        } catch (java.nio.file.NoSuchFileException e) {
            // déjà pris en charge par l'autre lecture du dépôt
        }
    }

    /**
     * Télécharge et installe la dernière version publiée si elle est plus récente que celles connues. Une erreur n'est
     * que signalée : la box démarre sur ce qu'elle a.
     *
     * <p>La version retenue comme exécutée ({@code knownSequence}) est téléchargée de nouveau si elle n'est plus
     * disponible (ni installée, ni livrée avec l'image) : {@link #choose} supprime une version installée altérée, et
     * sans ce nouveau téléchargement, la box ne démarrerait plus jusqu'à la version suivante de l'éditeur
     * (anti-retour en arrière).
     */
    public void fetch(UpdateServer server, long knownSequence, long bundledSequence) {
        try {
            SignedDocument document = server.latest();
            ReleaseManifest manifest = verifier.verifyManifest(document);
            long available = Math.max(highestInstalled(), bundledSequence);
            if (manifest.sequence() < knownSequence || manifest.sequence() <= available) {
                log.accept("Serveur de mises à jour : pas de version plus récente que n° "
                        + Math.max(knownSequence, available));
                return;
            }
            Path download = Files.createDirectories(dir.resolve("telechargement"))
                    .resolve(manifest.artifact().name());
            try {
                server.download(manifest.artifact(), download);
                versions.install(document, download);
            } finally {
                Files.deleteIfExists(download);
            }
            log.accept("Version " + manifest.label() + " téléchargée : installée");
        } catch (IOException | ReleaseException | DirectoryException | IllegalArgumentException e) {
            log.accept("Mise à jour par le serveur impossible : " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.accept("Mise à jour par le serveur interrompue");
        }
    }

    /**
     * Supprime ce que des installations ou téléchargements interrompus (coupure, arrêt) ont laissé depuis plus d'un
     * jour ; plus récent, un autre lanceur peut être en train de s'en servir. Un échec n'est que signalé.
     */
    public void removeLeftovers() {
        removeLeftovers(dir.resolve("versions"), InstalledVersions.STAGING);
        removeLeftovers(dir.resolve("telechargement"), "");
    }

    private void removeLeftovers(Path parent, String prefix) {
        if (!Files.isDirectory(parent)) {
            return;
        }
        FileTime limit = FileTime.from(clock.instant().minus(Duration.ofDays(1)));
        try (Stream<Path> paths = Files.list(parent)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().startsWith(prefix)).toList()) {
                if (Files.getLastModifiedTime(path).compareTo(limit) < 0) {
                    InstalledVersions.delete(path);
                    log.accept("Reste d'une installation interrompue supprimé : " + path.getFileName());
                }
            }
        } catch (IOException | UncheckedIOException e) {
            log.accept("Restes d'installations interrompues non supprimés : " + e);
        }
    }

    // --- Choix au démarrage ---

    /**
     * Choisit la version à exécuter : la plus récente des versions valides (version livrée avec l'image, versions
     * installées), enregistre son numéro, et supprime les versions installées plus anciennes.
     *
     * @param bundled artefact livré avec l'image ; son manifeste est à côté ({@code <artefact>.manifeste.json})
     * @throws ReleaseException si aucune version n'est valide, ou si la seule version valide est un retour en arrière
     */
    public Choice choose(Path bundled) throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        Path bundledManifest = Path.of(bundled + MANIFEST_SUFFIX);
        if (Files.exists(bundledManifest)) {
            candidate(bundledManifest, bundled, "livrée avec l'image").ifPresent(candidates::add);
        } else {
            log.accept("Version livrée avec l'image non signée (" + bundledManifest.getFileName() + " absent)");
        }
        for (Path version : versions.all()) {
            Optional<Candidate> c = readInstalled(version);
            if (c.isPresent()) {
                candidates.add(c.get());
            } else {
                // Version invalide (incomplète ou altérée) : supprimée, sinon elle bloquerait à jamais son
                // téléchargement (déjà « installée ») ; elle sera téléchargée de nouveau.
                InstalledVersions.delete(version);
            }
        }
        Candidate best = candidates.stream().max(Comparator.comparingLong(c -> c.manifest().sequence()))
                .orElseThrow(() -> new ReleaseException("Aucune version signée valide : la box ne démarre pas"));
        Optional<Installed> installed = installed();
        if (installed.isPresent() && best.manifest().sequence() < installed.get().sequence()) {
            throw new ReleaseException("Retour en arrière refusé : la box a déjà exécuté la version "
                    + installed.get().version() + " (n° " + installed.get().sequence() + "), la plus récente des "
                    + "versions valides est " + best.manifest().label());
        }
        if (installed.isEmpty() || best.manifest().sequence() > installed.get().sequence()) {
            Files.createDirectories(dir);
            Path state = dir.resolve("etat.json");
            Path temporary = dir.resolve("etat.json.nouveau");
            Files.writeString(temporary, Json.write(new Installed(best.manifest().sequence(),
                    best.manifest().version(), clock.instant())), StandardCharsets.UTF_8);
            // Forcé avant d'être renommé : un état vide après une coupure de courant empêcherait la box de démarrer.
            flusher.force(temporary);
            Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            flusher.force(dir);
            log.accept("Passage à la version " + best.manifest().label());
        }
        for (Path version : versions.all()) {
            if (InstalledVersions.sequence(version) < best.manifest().sequence()) {
                InstalledVersions.delete(version);
            }
        }
        log.accept("Démarrage sur la version " + best.manifest().label() + ", " + best.origin() + ", signature vérifiée");
        return new Choice(best.manifest(), best.jar());
    }

    private Optional<Candidate> readInstalled(Path version) {
        Path manifestFile = version.resolve(InstalledVersions.MANIFEST);
        try {
            ReleaseManifest manifest = ReleaseManifest.parse(SignedDocument.fromJson(Files.readString(manifestFile,
                    StandardCharsets.UTF_8)));
            if (manifest.sequence() != InstalledVersions.sequence(version)) {
                throw new ReleaseException("Numéro différent de celui du dossier");
            }
            return candidate(manifestFile, version.resolve(manifest.artifact().name()), "installée");
        } catch (IOException | RuntimeException e) {
            log.accept("Version installée " + version.getFileName() + " écartée : " + e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<Candidate> candidate(Path manifestFile, Path jar, String origin) {
        try {
            SignedDocument document = SignedDocument.fromJson(Files.readString(manifestFile, StandardCharsets.UTF_8));
            return Optional.of(new Candidate(verifier.verify(document, jar), jar, origin));
        } catch (IOException | RuntimeException e) {
            log.accept("Version " + origin + " écartée : " + e.getMessage());
            return Optional.empty();
        }
    }
}
