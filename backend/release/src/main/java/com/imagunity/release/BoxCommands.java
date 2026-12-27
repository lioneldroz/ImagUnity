package com.imagunity.release;

import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToIntFunction;

/**
 * Commandes du lanceur de la box : choisir la version à démarrer, télécharger une version plus récente, conclure
 * l'essai d'une nouvelle version.
 *
 * <p>Elles lisent leur configuration dans l'environnement :
 * <ul>
 *   <li>{@code IMAGUNITY_RELEASE_KEY} : clé publique de l'éditeur ; sans elle, la vérification est désactivée et la
 *       version livrée avec l'image démarre telle quelle, avec un avertissement ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_CODE} : son empreinte courte, vérifiée hors bande (sinon, refus de démarrer) ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_DIR} (défaut {@code /data/mises-a-jour}) : versions installées et dépôt manuel ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_BUNDLED} (défaut {@code /app/imagunity-box.jar}) : version livrée avec l'image ;</li>
 *   <li>{@code IMAGUNITY_UPDATE_URL} (facultatif) : serveur de mises à jour ;</li>
 *   <li>{@code IMAGUNITY_BOX_NAME} : nom de la box, pour les vagues du déploiement ;</li>
 *   <li>{@code IMAGUNITY_MAJ_ATTENTE}, {@code IMAGUNITY_MAJ_CALME}, {@code IMAGUNITY_MAJ_PAUSE} : délais de
 *       {@code surveiller} et de {@code mettre-a-jour}, en secondes ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_LAUNCHER} (défaut {@code /opt/imagunity/imagunity-release.jar}) : lanceur d'origine,
 *       et {@code IMAGUNITY_JAVA_OPTS}, options de la JVM données aux autres lanceurs ({@code amorcer}) ;</li>
 *   <li>{@code RUNTIME_DIRECTORY} : dossier d'exécution donné par systemd ;</li>
 *   <li>{@code IMAGUNITY_DATA_DIR} : données de la box, pour {@code preparer-base} seulement.</li>
 * </ul>
 */
final class BoxCommands {

    private static final String CHOICE = "choix";

    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final Map<String, String> environment;
    private final HttpClient http;

    BoxCommands(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment, HttpClient http) {
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.environment = environment;
        this.http = http;
    }

    /** @param trial une nouvelle version est mise à l'essai : quelqu'un rendra le verdict ({@link TrialWatch}) */
    void choose(boolean trial) throws IOException {
        String line = choice(trial);
        if (!trial) {
            out.println(line);
            return;
        }
        // Renommé une fois écrit : demarrer.sh et la surveillance ne lisent jamais un choix à moitié écrit.
        Path file = runtime().resolve(CHOICE);
        Path temporary = file.resolveSibling(CHOICE + ".nouveau");
        Files.writeString(temporary, line + "\n", StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private String choice(boolean trial) throws IOException {
        Path bundled = bundled();
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            err.println("Attention : vérification des mises à jour DÉSACTIVÉE (IMAGUNITY_RELEASE_KEY absent) : "
                    + "démarrage sur la version livrée avec l'image, sans vérification");
            return bundled + "\tnon-verifiee\t0";
        }
        ReleaseStore store = store();
        if (!trial) { // sinon, c'est la mise à jour de la nuit qui télécharge
            try {
                fetch(store, store.installed().map(ReleaseStore.Installed::sequence).orElse(0L), bundledSequence());
            } catch (InvalidUpdateUrlException e) {
                err.println("[mises à jour] " + e.getMessage()); // la box démarre sur ce qu'elle a
            }
        }
        ReleaseStore.Choice choice = store.choose(bundled, trial);
        String line = choice.jar() + "\t" + choice.manifest().version() + "\t" + choice.manifest().sequence();
        if (trial) {
            line += "\t" + choice.confirmed() + "\t" + store.lastRejected()
                    .map(r -> r.sequence() + "\t" + r.version()).orElse("0\t-");
        }
        return line;
    }

    /** Surveille le démarrage de la box, et rend le verdict sur une version à l'essai ; @return code de sortie */
    int watch() throws IOException {
        return new TrialWatch(new SystemdMachine(environment), new TrialWatch.Verdict() {
            @Override
            public void confirm(long sequence) throws IOException {
                BoxCommands.this.confirm(sequence);
            }

            @Override
            public void reject(long sequence) throws IOException {
                BoxCommands.this.reject(sequence);
            }
        }, choiceFile(), runtime().resolve("signalee"), seconds("IMAGUNITY_MAJ_ATTENTE", 600), pause(), out, err)
                .run();
    }

    /** Mise à jour automatique de la nuit ; @return code de sortie */
    int update() throws IOException {
        return new NightlyUpdate(new SystemdMachine(environment), this::searchAll, seconds("IMAGUNITY_MAJ_CALME", 3600),
                pause(), out, err).run();
    }

    /**
     * Lit et vérifie ce que publie le serveur, sans rien installer : la preuve que la box peut encore se mettre à jour.
     *
     * @param complete télécharge aussi le lanceur publié, dans un fichier temporaire
     */
    void query(boolean complete) throws IOException {
        UpdateServer server = server();
        if (server == null) {
            throw new ReleaseException("IMAGUNITY_UPDATE_URL absent : pas de serveur de mises à jour");
        }
        PublisherKey key = publisherKey();
        boolean read = verified(server, new ReleaseVerifier(key.key(), ReleaseManifest.BOX), false);
        read |= verified(server.launcher(), new ReleaseVerifier(key.key(), ReleaseManifest.LAUNCHER), complete);
        if (!read) {
            throw new ReleaseException("rien de publié sur le serveur de mises à jour");
        }
    }

    /** @return faux si le serveur ne publie rien ici */
    private boolean verified(UpdateServer server, ReleaseVerifier verifier, boolean download) throws IOException {
        try {
            SignedDocument document = server.latest();
            ReleaseManifest manifest = verifier.verifyManifest(document);
            if (download) {
                Path file = Files.createTempFile("imagunity-lanceur", ".jar");
                try {
                    server.download(manifest.artifact(), file);
                    verifier.verify(document, file);
                } finally {
                    Files.deleteIfExists(file);
                }
            }
            log("Serveur de mises à jour lu : " + manifest.product() + " " + manifest.label());
            return true;
        } catch (UpdateServer.NotFoundException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReleaseException("Lecture du serveur interrompue", e);
        }
    }

    /**
     * Exécute une commande des services avec le lanceur en place ({@link Bootstrap}). Ce qui touche aux lanceurs
     * n'empêche jamais la box de démarrer : au moindre problème, le lanceur d'origine sert.
     *
     * @param original exécute une commande avec le lanceur d'origine, ce programme-ci
     */
    int bootstrap(ToIntFunction<String[]> original, String... command) {
        String name = command.length == 0 ? "" : command[0];
        if (!List.of("choisir", "surveiller", "mettre-a-jour").contains(name)) {
            throw new Options.UsageException("Commande inconnue de l'amorce : " + name);
        }
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            return original.applyAsInt(command); // vérification désactivée : pas d'autre lanceur que celui d'origine
        }
        try {
            Path choice = name.equals("choisir") ? runtime().resolve(CHOICE) : choiceFile();
            Bootstrap bootstrap = new Bootstrap(launchers(), new LauncherProcess(original,
                    environment.get("IMAGUNITY_JAVA_OPTS")), new SystemdMachine(environment), choice,
                    seconds("IMAGUNITY_MAJ_ATTENTE", 600).multipliedBy(2), server() != null, clock, this::log);
            return switch (name) {
                case "choisir" -> bootstrap.choose();
                case "surveiller" -> bootstrap.watch();
                default -> bootstrap.update();
            };
        } catch (IOException | RuntimeException e) {
            log("Amorce : " + e.getMessage() + " ; lanceur d'origine");
            return original.applyAsInt(command);
        }
    }

    private LauncherStore launchers() throws IOException {
        return new LauncherStore(releases(), Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_LAUNCHER",
                "/opt/imagunity/imagunity-release.jar")), new ReleaseVerifier(publisherKey().key(),
                ReleaseManifest.LAUNCHER), clock, this::log);
    }

    private Path releases() {
        return Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_DIR", "/data/mises-a-jour"));
    }

    /** Choix écrit par {@code choisir}, lu par les autres services. */
    private Path choiceFile() {
        return Path.of(environment.getOrDefault("IMAGUNITY_CHOIX", "/run/imagunity-choix/" + CHOICE));
    }

    private Duration pause() {
        return seconds("IMAGUNITY_MAJ_PAUSE", 5);
    }

    private Duration seconds(String name, int byDefault) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            return Duration.ofSeconds(byDefault);
        }
        try {
            return Duration.ofSeconds(Integer.parseUnsignedInt(value.strip()));
        } catch (NumberFormatException e) {
            throw new ReleaseException(name + " invalide, nombre de secondes attendu : " + value, e);
        }
    }

    /** Dossier d'exécution du service, donné par systemd. */
    private Path runtime() {
        String directory = environment.get("RUNTIME_DIRECTORY");
        if (directory == null || directory.isBlank()) {
            throw new ReleaseException("RUNTIME_DIRECTORY absent : commande à lancer par son service systemd");
        }
        return Path.of(directory);
    }

    /** La box répond sur cette version : essai réussi. */
    void confirm(long sequence) throws IOException {
        openStore().confirm(bundled(), sequence);
    }

    /** La box ne répond pas sur cette version : essai manqué, le démarrage suivant reprend la précédente. */
    void reject(long sequence) throws IOException {
        openStore().reject(bundled(), sequence);
    }

    /** Copie ou remet en place la base de la box, avant son démarrage et sous son compte ({@link BoxDatabase}). */
    void prepareDatabase(long sequence, long confirmed) throws IOException {
        String data = environment.get("IMAGUNITY_DATA_DIR");
        if (data == null || data.isBlank()) {
            throw new ReleaseException("IMAGUNITY_DATA_DIR absent : dossier de la base de la box inconnu");
        }
        new BoxDatabase(Path.of(data), DurableFiles::force, this::log).prepare(sequence, confirmed);
    }

    /**
     * Mise à jour automatique, la box en marche : importe le dépôt et interroge le serveur, sans rien démarrer ni
     * changer la version retenue comme exécutée. Le planificateur redémarre la box si une version plus récente est
     * prête ; c'est {@code choisir}, au démarrage, qui la revérifie et la retient.
     */
    void download() throws IOException {
        NightlyUpdate.Found found = search();
        out.println((found.newer() ? "nouvelle\t" : "a-jour\t") + found.sequence());
    }

    /**
     * Le lanceur d'abord : s'il y en a un nouveau, la box attend la nuit suivante. Sauf si elle ne répond pas : elle a
     * d'abord besoin d'une version qui la répare, et un lanceur essayé sur une box en panne serait écarté à tort.
     */
    private NightlyUpdate.Found searchAll() throws IOException {
        try {
            Optional<Long> launcher = new SystemdMachine(environment).answers()
                    ? launchers().search(server(), box()) : Optional.empty();
            if (launcher.isPresent()) {
                return new NightlyUpdate.Found(true, launcher.get(), true);
            }
        } catch (IOException | ReleaseException | TrustException e) {
            log("Recherche d'un lanceur impossible : " + e.getMessage()); // celle de la box continue
        }
        return search();
    }

    private NightlyUpdate.Found search() throws IOException {
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            throw new ReleaseException("vérification des mises à jour désactivée (IMAGUNITY_RELEASE_KEY absent) : "
                    + "pas de mise à jour automatique");
        }
        ReleaseStore store = store();
        long running = store.installed().map(ReleaseStore.Installed::sequence).orElse(0L);
        long bundledSequence = bundledSequence();
        // Version retenue comme exécutée, mais plus disponible (supprimée au démarrage car altérée) : la box ne démarre
        // plus. Téléchargée de nouveau, elle impose un redémarrage, comme une version plus récente.
        boolean missing = running > 0 && store.highestInstalled() < running && bundledSequence < running;
        fetch(store, running, bundledSequence);
        long ready = store.highestInstalled();
        boolean newer = ready > running || (missing && ready == running);
        return new NightlyUpdate.Found(newer, newer ? ready : running, false);
    }

    private void log(String message) {
        err.println("[mises à jour] " + message);
    }

    /** Versions de la box, après vérification de l'empreinte de l'éditeur, dépôt manuel importé. */
    private ReleaseStore store() throws IOException {
        ReleaseStore store = boxStore();
        store.removeLeftovers();
        store.importDepot();
        return store;
    }

    private ReleaseStore openStore() throws IOException {
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            throw new ReleaseException("vérification des mises à jour désactivée (IMAGUNITY_RELEASE_KEY absent) : "
                    + "pas d'essai de version");
        }
        return boxStore();
    }

    private ReleaseStore boxStore() throws IOException {
        return new ReleaseStore(releases(), new ReleaseVerifier(publisherKey().key(), ReleaseManifest.BOX), clock,
                this::log);
    }

    /** Clé de l'éditeur, son empreinte vérifiée. */
    private PublisherKey publisherKey() throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(environment.get("IMAGUNITY_RELEASE_KEY")));
        String actual = key.key().shortCode();
        if (!key.key().hasShortCode(environment.get("IMAGUNITY_RELEASE_CODE"))) {
            throw new ReleaseException("empreinte de l'éditeur non confirmée : la clé installée a l'empreinte " + actual
                    + " ; après l'avoir vérifiée hors bande, la recopier dans IMAGUNITY_RELEASE_CODE");
        }
        return key;
    }

    /** Interroge le serveur de mises à jour, s'il y en a un ({@code IMAGUNITY_UPDATE_URL}). */
    private void fetch(ReleaseStore store, long running, long bundledSequence) {
        UpdateServer server = server();
        if (server != null) {
            store.fetch(server, running, bundledSequence, box());
        }
    }

    /** Serveur de mises à jour, ou {@code null} si la box n'en a pas. */
    private UpdateServer server() {
        String url = environment.get("IMAGUNITY_UPDATE_URL");
        return url == null || url.isBlank() ? null : new UpdateServer(updateServer(url), http);
    }

    /**
     * Ce qui distingue cette box des autres : son nom, et l'identifiant de la machine s'il est lisible (deux box
     * peuvent porter le même nom). Le compte des mises à jour ne peut pas lire l'identité de la box.
     */
    private String box() {
        String machine;
        try {
            machine = Files.readString(Path.of("/etc/machine-id"), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            machine = "";
        }
        return environment.getOrDefault("IMAGUNITY_BOX_NAME", "") + "\n" + machine;
    }

    private static URI updateServer(String url) {
        try {
            return new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidUpdateUrlException("IMAGUNITY_UPDATE_URL invalide : " + e.getMessage());
        }
    }

    /** Version livrée avec l'image. */
    private Path bundled() {
        return Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_BUNDLED", "/app/imagunity-box.jar"));
    }

    /** Numéro de la version livrée avec l'image, d'après son manifeste ; 0 s'il est absent ou illisible. */
    private long bundledSequence() {
        Path manifest = Path.of(bundled() + ReleaseStore.MANIFEST_SUFFIX);
        try {
            return ReleaseManifest.parse(SignedDocument.fromJson(Files.readString(manifest,
                    StandardCharsets.UTF_8))).sequence();
        } catch (IOException | RuntimeException e) {
            return 0; // pas de version livrée signée : choose la refuse de toute façon
        }
    }

    /** Adresse du serveur de mises à jour mal écrite. */
    private static final class InvalidUpdateUrlException extends ReleaseException {

        InvalidUpdateUrlException(String message) {
            super(message);
        }
    }
}
