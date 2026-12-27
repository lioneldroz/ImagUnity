package com.imagunity.release;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Lanceurs de la box : celui d'origine, à root dans {@code /opt/imagunity}, et ceux installés par les mises à jour, dans
 * {@code <dossier des mises à jour>/lanceur} ({@link ReleaseStore}, mêmes fichiers que pour la box).
 *
 * <pre>
 * lanceur/essai.json      lanceur à l'essai, et où en est l'essai
 * lanceur/a-signaler      lanceur écarté depuis la dernière alerte
 * lanceur/en-place.json   lanceur en place, lu par la box pour son compte rendu au site central
 * lanceur/recherche       date de la dernière lecture réussie du serveur de mises à jour
 * </pre>
 *
 * <p>Écrits par un lanceur, ces fichiers sont relus par un autre, plus ancien ou plus récent : un champ inconnu est
 * ignoré.
 */
final class LauncherStore {

    static final String FOLDER = "lanceur";
    private static final String TRIAL = "essai.json";
    private static final String REPORT = "a-signaler";
    private static final String IN_PLACE = "en-place.json";
    private static final String SEARCH = "recherche";

    /**
     * Un lanceur prêt à servir.
     *
     * @param sequence son numéro ; 0 pour un lanceur d'origine non signé
     * @param version  sa version
     * @param jar      fichier vérifié ; {@code null} pour le lanceur d'origine
     */
    record Launcher(long sequence, String version, Path jar) {

        String label() {
            return sequence == 0 ? "d'origine" : version + " (n° " + sequence + ")" + (original() ? ", d'origine" : "");
        }

        boolean original() {
            return jar == null;
        }
    }

    /**
     * Lanceurs utilisables.
     *
     * @param stable    dernier lanceur confirmé, ou celui d'origine
     * @param candidate lanceur plus récent, jamais confirmé
     */
    record Selection(Launcher stable, Optional<Launcher> candidate) {
    }

    /**
     * Où en est l'essai d'un lanceur.
     *
     * @param sequence numéro du lanceur
     * @param starts   démarrages de la box tentés avec lui, sans verdict
     * @param chosen   au dernier démarrage, il a choisi la version de la box ; faux tant qu'il n'a pas fini
     * @param serves   la box répond avec lui, et il a mené sa surveillance à terme ; reste à lire le serveur
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Trial(long sequence, int starts, boolean chosen, boolean serves) {
    }

    /** Écrit par l'amorce, lu par la box (LauncherState, module directory). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record InPlace(String version, long sequence, String rejectedVersion, long rejectedSequence, int base,
                           Instant serverReadAt) {
    }

    private final Path dir;
    private final Path original;
    private final ReleaseVerifier verifier;
    private final ReleaseStore store;
    private final Clock clock;
    private final Consumer<String> log;

    /**
     * @param releases dossier des mises à jour de la box
     * @param original lanceur d'origine ; son manifeste signé est à côté, s'il en a un
     * @param verifier vérifie le produit {@link ReleaseManifest#LAUNCHER}
     */
    LauncherStore(Path releases, Path original, ReleaseVerifier verifier, Clock clock, Consumer<String> log) {
        this.dir = releases.resolve(FOLDER);
        this.original = original;
        this.verifier = verifier;
        this.store = new ReleaseStore(dir, verifier, clock, message -> log.accept("Lanceur : " + message));
        this.clock = clock;
        this.log = log;
    }

    /**
     * Lanceurs utilisables, chacun vérifié. Un lanceur confirmé, mais altéré ou disparu, cède la place à celui
     * d'origine ; il sera téléchargé de nouveau.
     */
    Selection select() throws IOException {
        Launcher origin = original();
        List<ReleaseStore.Choice> valid = store.valid();
        long confirmed = confirmed();
        Launcher stable = origin;
        if (confirmed > origin.sequence()) {
            Optional<Launcher> installed = valid.stream().filter(c -> c.manifest().sequence() == confirmed).findFirst()
                    .map(LauncherStore::launcher);
            if (installed.isEmpty()) {
                log.accept("Lanceur n° " + confirmed + " absent ou altéré : lanceur d'origine, en attendant de le "
                        + "télécharger de nouveau");
            }
            stable = installed.orElse(origin);
        }
        long known = Math.max(confirmed, origin.sequence());
        return new Selection(stable, valid.stream().filter(c -> c.manifest().sequence() > known).findFirst()
                .map(LauncherStore::launcher));
    }

    private static Launcher launcher(ReleaseStore.Choice choice) {
        return new Launcher(choice.manifest().sequence(), choice.manifest().version(), choice.jar());
    }

    private Launcher original() {
        Path manifest = Path.of(original + ReleaseStore.MANIFEST_SUFFIX);
        if (Files.exists(manifest)) {
            try {
                ReleaseManifest signed = verifier.verify(SignedDocument.fromJson(Files.readString(manifest,
                        StandardCharsets.UTF_8)), original);
                return new Launcher(signed.sequence(), signed.version(), null);
            } catch (IOException | RuntimeException e) {
                log.accept("Manifeste du lanceur d'origine ignoré : " + e.getMessage());
            }
        }
        String version;
        try {
            version = VersionRegistry.jarVersion(original).orElse("?");
        } catch (IOException e) {
            version = "?";
        }
        return new Launcher(0, version, null);
    }

    private long confirmed() {
        return store.installed().map(ReleaseStore.Installed::sequence).orElse(0L);
    }

    void importDepot() throws IOException {
        store.removeLeftovers();
        store.importDepot();
    }

    /**
     * Cherche un lanceur plus récent dans le dépôt manuel, puis sur le serveur.
     *
     * @return numéro du lanceur à mettre à l'essai au prochain démarrage de la box ; vide s'il n'y en a pas, ou si son
     *         essai est déjà en cours
     */
    Optional<Long> search(UpdateServer server, String box) throws IOException {
        importDepot();
        long origin = original().sequence();
        if (server != null) {
            store.fetch(server.launcher(), confirmed(), origin, box);
        }
        long highest = store.highestInstalled();
        boolean serving = trial().filter(t -> t.sequence() == highest && t.serves()).isPresent();
        return highest > Math.max(confirmed(), origin) && !serving ? Optional.of(highest) : Optional.empty();
    }

    // --- Essai ---

    Optional<Trial> trial() {
        return read(TRIAL).flatMap(text -> {
            try {
                return Optional.of(Json.read(text, Trial.class, "Essai du lanceur"));
            } catch (TrustException e) {
                log.accept(e.getMessage() + " : essai repris du début");
                return Optional.empty();
            }
        });
    }

    void save(Trial trial) throws IOException {
        write(TRIAL, Json.write(trial));
    }

    void confirm(Launcher launcher) throws IOException {
        store.confirm(null, launcher.sequence());
        Files.deleteIfExists(dir.resolve(TRIAL));
    }

    /** Écarte ce lanceur : il ne sera ni essayé ni téléchargé de nouveau. L'alerte du site partira à la surveillance. */
    void reject(Launcher launcher, String reason) throws IOException {
        store.reject(null, launcher.sequence());
        write(REPORT, "Lanceur " + launcher.label() + " écarté : " + reason);
        Files.deleteIfExists(dir.resolve(TRIAL));
    }

    /** Lanceur écarté depuis le dernier appel, à signaler. */
    Optional<String> takeReport() throws IOException {
        Optional<String> report = read(REPORT);
        Files.deleteIfExists(dir.resolve(REPORT));
        return report;
    }

    // --- Lecture du serveur ---

    void searched() throws IOException {
        write(SEARCH, clock.instant().toString());
    }

    /** Dernière lecture réussie ; maintenant, s'il n'y en a pas encore eu. */
    Instant lastSearch() throws IOException {
        Optional<String> last = read(SEARCH);
        if (last.isPresent()) {
            try {
                return Instant.parse(last.get().strip());
            } catch (java.time.format.DateTimeParseException e) {
                log.accept("Date de la dernière recherche illisible : remise à maintenant");
            }
        }
        searched();
        return clock.instant();
    }

    /**
     * Écrit ce que la box annoncera au site central. Un échec n'est que signalé.
     *
     * @param base      numéro de la base ({@link Bootstrap#BASE})
     * @param hasServer la box a un serveur de mises à jour
     */
    void announce(int base, boolean hasServer) {
        try {
            Launcher launcher = select().stable();
            Optional<ReleaseStore.Rejected> rejected = store.lastRejected();
            String content = Json.write(new InPlace(launcher.version(), launcher.sequence(),
                    rejected.map(ReleaseStore.Rejected::version).orElse(null),
                    rejected.map(ReleaseStore.Rejected::sequence).orElse(0L), base, hasServer ? lastSearch() : null));
            if (!read(IN_PLACE).equals(Optional.of(content))) {
                write(IN_PLACE, content);
            }
        } catch (IOException | RuntimeException e) {
            log.accept("Lanceur en place non annoncé : " + e.getMessage());
        }
    }

    private Optional<String> read(String name) {
        try {
            return Optional.of(Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            log.accept("Fichier du lanceur illisible (" + name + ") : " + e);
            return Optional.empty();
        }
    }

    /** Sur le disque avant de continuer : après une coupure de courant, l'essai en cours est connu. */
    private void write(String name, String content) throws IOException {
        Files.createDirectories(dir);
        Path temporary = dir.resolve(name + ".nouveau");
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        DurableFiles.force(temporary);
        Files.move(temporary, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.force(dir);
    }
}
