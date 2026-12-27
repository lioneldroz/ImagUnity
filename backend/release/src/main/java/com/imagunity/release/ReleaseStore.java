package com.imagunity.release;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Versions d'un produit, côté box ({@link ReleaseManifest#BOX} ou, dans son propre dossier,
 * {@link ReleaseManifest#LAUNCHER}) : versions installées, dépôt manuel, téléchargement, choix au démarrage.
 *
 * <pre>
 * &lt;dossier&gt;/etat.json                       dernière version exécutée (anti-retour en arrière)
 * &lt;dossier&gt;/etat.copie.json                 second exemplaire, si le premier est abîmé
 * &lt;dossier&gt;/ecartees.json                   versions écartées après un essai manqué
 * &lt;dossier&gt;/versions/&lt;n°&gt;/manifeste.json     version installée : manifeste signé
 * &lt;dossier&gt;/versions/&lt;n°&gt;/&lt;artefact&gt;         et son artefact
 * &lt;dossier&gt;/depot/                          dépôt manuel : &lt;artefact&gt; et &lt;artefact&gt;.manifeste.json
 * &lt;dossier&gt;/depot/refusees/                 pièces déposées refusées, gardées pour examen
 * </pre>
 *
 * <p>Rien n'est installé sans avoir été vérifié ; une version est installée d'un coup (dossier renommé). Au démarrage,
 * la version valide de numéro le plus haut est choisie, entre la version livrée avec l'image et les versions installées
 * ; une version de numéro inférieur à la dernière exécutée est refusée.
 *
 * <p><b>Essai d'une nouvelle version</b> ({@link #choose(Path, boolean)}) : tant que la box n'a pas répondu, la version
 * n'est pas retenue comme exécutée, et la précédente reste sur le disque. {@link #confirm} la retient, et interdit alors
 * tout retour ; {@link #reject} l'écarte, et le démarrage suivant reprend la précédente. Le retour n'est donc possible
 * que vers la version précédente, et jamais après une confirmation.
 */
public final class ReleaseStore {

    /** Suffixe du manifeste signé d'un artefact. */
    public static final String MANIFEST_SUFFIX = ".manifeste.json";

    private final Path dir;
    private final ReleaseVerifier verifier;
    private final Clock clock;
    private final Consumer<String> log;
    private final InstalledVersions versions;
    private final ExecutedVersion executed;
    private final RejectedVersions rejected;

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
        this.versions = new InstalledVersions(dir, verifier, flusher);
        this.executed = new ExecutedVersion(dir, flusher);
        this.rejected = new RejectedVersions(dir, flusher, log);
    }

    /**
     * Dernière version exécutée.
     *
     * @param sequence numéro de version
     * @param version  version affichée
     * @param at       date du premier démarrage sur cette version
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Installed(long sequence, String version, Instant at) {
    }

    /**
     * Version retenue pour démarrer.
     *
     * @param manifest  manifeste vérifié
     * @param jar       artefact vérifié
     * @param confirmed numéro de la dernière version retenue comme exécutée ; inférieur à celui du manifeste pendant
     *                  l'essai d'une nouvelle version, égal sinon
     */
    public record Choice(ReleaseManifest manifest, Path jar, long confirmed) {
    }

    /**
     * Version écartée après un essai manqué.
     *
     * @param sequence numéro de version
     * @param version  version affichée
     * @param at       date de la mise à l'écart
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Rejected(long sequence, String version, Instant at) {
    }

    private record Candidate(ReleaseManifest manifest, Path jar, String origin) {
    }

    /** @throws ReleaseException si l'état est illisible */
    public Optional<Installed> installed() {
        return executed.read().installed();
    }

    /**
     * Plus haut numéro parmi les versions installées (chacune vérifiée avant son installation), hors versions
     * écartées ; ou 0.
     */
    public long highestInstalled() throws IOException {
        return versions.all().stream().mapToLong(InstalledVersions::sequence).filter(n -> !rejected.contains(n)).max()
                .orElse(0);
    }

    /** Version écartée la plus récente, tant qu'aucune version plus récente n'est confirmée. */
    public Optional<Rejected> lastRejected() {
        return rejected.latest();
    }

    // --- Arrivée de nouvelles versions ---

    /** Installe les versions déposées à la main dans {@code depot/} ; les pièces refusées sont mises de côté. */
    public void importDepot() throws IOException {
        new ManualDeposit(dir.resolve("depot"), verifier, versions, rejected, clock, log).install();
    }

    /**
     * Télécharge et installe la dernière version publiée si elle est plus récente que celles connues. Une erreur n'est
     * que signalée : la box démarre sur ce qu'elle a.
     *
     * <p>La version retenue comme exécutée ({@code knownSequence}) est téléchargée de nouveau si elle n'est plus
     * disponible (ni installée, ni livrée avec l'image) : {@link #choose} supprime une version installée altérée, et
     * sans ce nouveau téléchargement, la box ne démarrerait plus jusqu'à la version suivante de l'éditeur
     * (anti-retour en arrière). Elle n'attend pas les vagues du déploiement : la box l'a déjà confirmée.
     *
     * @param box ce qui distingue cette box des autres, pour les vagues du déploiement ({@link Rollout})
     */
    public void fetch(UpdateServer server, long knownSequence, long bundledSequence, String box) {
        try {
            SignedDocument document = server.latest();
            ReleaseManifest manifest = verifier.verifyManifest(document);
            long available = Math.max(highestInstalled(), bundledSequence);
            if (manifest.sequence() < knownSequence || manifest.sequence() <= available) {
                log.accept("Serveur de mises à jour : pas de version plus récente que n° "
                        + Math.max(knownSequence, available));
                return;
            }
            if (rejected.contains(manifest.sequence())) {
                log.accept("Serveur de mises à jour : version " + manifest.label() + " écartée par cette box après un "
                        + "essai manqué, attente d'une version suivante");
                return;
            }
            String waiting = manifest.sequence() == knownSequence ? null
                    : server.rollout().map(r -> r.waiting(box, manifest.sequence())).orElse(null);
            if (waiting != null) {
                log.accept("Serveur de mises à jour : version " + manifest.label() + " disponible, " + waiting);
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
        } catch (UpdateServer.NotFoundException e) {
            log.accept("Serveur de mises à jour : rien de publié (" + e.getMessage() + ")");
        } catch (IOException | ReleaseException | TrustException | IllegalArgumentException e) {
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

    /** Choisit la version à exécuter, retenue aussitôt comme exécutée : {@link #choose(Path, boolean)} sans essai. */
    public Choice choose(Path bundled) throws IOException {
        return choose(bundled, false);
    }

    /**
     * Choisit la version à exécuter : la plus récente des versions valides (version livrée avec l'image, versions
     * installées), enregistre son numéro, et supprime les versions installées plus anciennes. Les versions écartées ne
     * comptent pas.
     *
     * @param bundled artefact livré avec l'image ; son manifeste est à côté ({@code <artefact>.manifeste.json})
     * @param trial   met une nouvelle version à l'essai : elle n'est retenue qu'une fois confirmée ({@link #confirm}).
     *                Sans effet s'il n'y a pas de version vers laquelle revenir (première installation, par exemple)
     * @throws ReleaseException si aucune version n'est valide, ou si la seule version valide est un retour en arrière
     */
    public Choice choose(Path bundled, boolean trial) throws IOException {
        List<Candidate> candidates = candidates(bundled);
        Candidate best = candidates.stream().max(Comparator.comparingLong(c -> c.manifest().sequence()))
                .orElseThrow(() -> new ReleaseException("Aucune version signée valide : la box ne démarre pas"));
        ExecutedVersion.Read state = executed.read();
        Optional<Installed> installed = state.installed();
        if (installed.isPresent() && best.manifest().sequence() < installed.get().sequence()) {
            throw new ReleaseException("Retour en arrière refusé : la box a déjà exécuté la version "
                    + installed.get().version() + " (n° " + installed.get().sequence() + "), la plus récente des "
                    + "versions valides est " + best.manifest().label());
        }
        boolean newer = installed.isEmpty() || best.manifest().sequence() > installed.get().sequence();
        boolean onTrial = trial && newer && installed.isPresent() && candidates.stream().anyMatch(c -> c != best
                && c.manifest().sequence() >= installed.get().sequence());
        if (newer && !onTrial) {
            retain(best.manifest());
            log.accept("Passage à la version " + best.manifest().label());
        } else if (!state.intact()) {
            executed.save(installed.get());
        }
        long confirmed = onTrial ? installed.get().sequence() : best.manifest().sequence();
        if (onTrial) {
            log.accept("Essai de la version " + best.manifest().label() + " : la version précédente reste prête si la "
                    + "box ne répond pas");
        }
        if (!state.unreadable().isEmpty()) {
            log.accept("État des mises à jour illisible, rétabli d'après son autre exemplaire : "
                    + String.join(", ", state.unreadable()));
        }
        removeOlderThan(confirmed);
        log.accept("Démarrage sur la version " + best.manifest().label() + ", " + best.origin()
                + ", signature vérifiée");
        return new Choice(best.manifest(), best.jar(), confirmed);
    }

    /** Versions installées valides et non écartées, la plus récente en tête. Les autres sont supprimées. */
    List<Choice> valid() throws IOException {
        long confirmed = installed().map(Installed::sequence).orElse(0L);
        return candidates(null).stream().map(c -> new Choice(c.manifest(), c.jar(), confirmed))
                .sorted(Comparator.comparingLong((Choice c) -> c.manifest().sequence()).reversed()).toList();
    }

    private void retain(ReleaseManifest manifest) throws IOException {
        executed.save(new Installed(manifest.sequence(), manifest.version(), clock.instant()));
        rejected.forgetUpTo(manifest.sequence());
    }

    private void removeOlderThan(long sequence) throws IOException {
        for (Path version : versions.all()) {
            if (InstalledVersions.sequence(version) < sequence) {
                InstalledVersions.delete(version);
            }
        }
    }

    // --- Verdict d'un essai ---

    /**
     * La box répond sur la version à l'essai : elle est retenue comme exécutée, tout retour en arrière est désormais
     * refusé, et les versions plus anciennes sont supprimées. Sans effet si elle l'était déjà.
     *
     * @throws ReleaseException si cette version n'est pas une version valide de la box
     */
    public void confirm(Path bundled, long sequence) throws IOException {
        if (isConfirmed(sequence)) {
            return;
        }
        ReleaseManifest manifest = onTrial(bundled, sequence);
        retain(manifest);
        removeOlderThan(sequence);
        log.accept("Version " + manifest.label() + " confirmée");
    }

    /**
     * La box ne répond pas sur la version à l'essai : elle est écartée, et le démarrage suivant reprend la précédente.
     *
     * @throws ReleaseException si cette version est déjà confirmée (le retour en arrière reste refusé), ou n'est pas une
     *                          version valide de la box
     */
    public void reject(Path bundled, long sequence) throws IOException {
        if (isConfirmed(sequence)) {
            throw new ReleaseException("Version n° " + sequence + " déjà confirmée : retour en arrière refusé");
        }
        ReleaseManifest manifest = onTrial(bundled, sequence);
        rejected.add(sequence, manifest.version(), clock.instant());
        log.accept("Version " + manifest.label() + " écartée après un essai manqué");
    }

    private boolean isConfirmed(long sequence) {
        return installed().map(Installed::sequence).orElse(0L) >= sequence;
    }

    private ReleaseManifest onTrial(Path bundled, long sequence) throws IOException {
        return candidates(bundled).stream().map(Candidate::manifest).filter(m -> m.sequence() == sequence).findFirst()
                .orElseThrow(() -> new ReleaseException("Version n° " + sequence + " absente de cette box, ou écartée"));
    }

    /**
     * Versions valides et non écartées, de l'image ou installées ; les autres versions installées sont supprimées.
     *
     * @param bundled artefact livré avec l'image ; {@code null} : versions installées seulement
     */
    private List<Candidate> candidates(Path bundled) throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        if (bundled != null) {
            Path bundledManifest = Path.of(bundled + MANIFEST_SUFFIX);
            if (Files.exists(bundledManifest)) {
                candidate(bundledManifest, bundled, "livrée avec l'image")
                        .filter(c -> !rejected.contains(c.manifest().sequence())).ifPresent(candidates::add);
            } else {
                log.accept("Version livrée avec l'image non signée (" + bundledManifest.getFileName() + " absent)");
            }
        }
        for (Path version : versions.all()) {
            if (rejected.contains(InstalledVersions.sequence(version))) {
                InstalledVersions.delete(version);
                continue;
            }
            Optional<Candidate> c = readInstalled(version);
            if (c.isPresent()) {
                candidates.add(c.get());
            } else {
                // Version invalide (incomplète ou altérée) : supprimée, sinon elle bloquerait à jamais son
                // téléchargement (déjà « installée ») ; elle sera téléchargée de nouveau.
                InstalledVersions.delete(version);
            }
        }
        return candidates;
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
