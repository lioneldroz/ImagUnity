package com.imagunity.release;

import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

/**
 * Commandes du lanceur de la box : choisir la version à démarrer, télécharger une version plus récente.
 *
 * <p>Elles lisent leur configuration dans l'environnement :
 * <ul>
 *   <li>{@code IMAGUNITY_RELEASE_KEY} : clé publique de l'éditeur ; sans elle, la vérification est désactivée et la
 *       version livrée avec l'image démarre telle quelle, avec un avertissement ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_CODE} : son empreinte courte, vérifiée hors bande (sinon, refus de démarrer) ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_DIR} (défaut {@code /data/mises-a-jour}) : versions installées et dépôt manuel ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_BUNDLED} (défaut {@code /app/imagunity-box.jar}) : version livrée avec l'image ;</li>
 *   <li>{@code IMAGUNITY_UPDATE_URL} (facultatif) : serveur de mises à jour.</li>
 * </ul>
 */
final class BoxCommands {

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

    void choose() throws IOException {
        Path bundled = bundled();
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            err.println("Attention : vérification des mises à jour DÉSACTIVÉE (IMAGUNITY_RELEASE_KEY absent) : "
                    + "démarrage sur la version livrée avec l'image, sans vérification");
            out.println(bundled + "\tnon-verifiee\t0");
            return;
        }
        ReleaseStore store = store(keyFile);
        try {
            fetch(store, store.installed().map(ReleaseStore.Installed::sequence).orElse(0L), bundledSequence());
        } catch (InvalidUpdateUrlException e) {
            err.println("[mises à jour] " + e.getMessage()); // la box démarre sur ce qu'elle a
        }
        ReleaseStore.Choice choice = store.choose(bundled);
        out.println(choice.jar() + "\t" + choice.manifest().version() + "\t" + choice.manifest().sequence());
    }

    /**
     * Mise à jour automatique, la box en marche : importe le dépôt et interroge le serveur, sans rien démarrer ni
     * changer la version retenue comme exécutée. Le planificateur redémarre la box si une version plus récente est
     * prête ; c'est {@code choisir}, au démarrage, qui la revérifie et la retient.
     */
    void download() throws IOException {
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            throw new ReleaseException("vérification des mises à jour désactivée (IMAGUNITY_RELEASE_KEY absent) : "
                    + "pas de mise à jour automatique");
        }
        ReleaseStore store = store(keyFile);
        long running = store.installed().map(ReleaseStore.Installed::sequence).orElse(0L);
        long bundledSequence = bundledSequence();
        // Version retenue comme exécutée, mais plus disponible (supprimée au démarrage car altérée) : la box ne démarre
        // plus. Téléchargée de nouveau, elle impose un redémarrage, comme une version plus récente.
        boolean missing = running > 0 && store.highestInstalled() < running && bundledSequence < running;
        fetch(store, running, bundledSequence);
        long ready = store.highestInstalled();
        out.println(ready > running || (missing && ready == running) ? "nouvelle\t" + ready : "a-jour\t" + running);
    }

    /** Dépôt des versions, après vérification de l'empreinte de l'éditeur. */
    private ReleaseStore store(String keyFile) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(keyFile));
        String actual = key.key().shortCode();
        if (!key.key().hasShortCode(environment.get("IMAGUNITY_RELEASE_CODE"))) {
            throw new ReleaseException("empreinte de l'éditeur non confirmée : la clé installée a l'empreinte " + actual
                    + " ; après l'avoir vérifiée hors bande, la recopier dans IMAGUNITY_RELEASE_CODE");
        }
        ReleaseStore store = new ReleaseStore(Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_DIR",
                "/data/mises-a-jour")), new ReleaseVerifier(key.key(), ReleaseManifest.BOX), clock,
                message -> err.println("[mises à jour] " + message));
        store.removeLeftovers();
        store.importDepot();
        return store;
    }

    /** Interroge le serveur de mises à jour, s'il y en a un ({@code IMAGUNITY_UPDATE_URL}). */
    private void fetch(ReleaseStore store, long running, long bundledSequence) {
        String url = environment.get("IMAGUNITY_UPDATE_URL");
        if (url != null && !url.isBlank()) {
            store.fetch(new UpdateServer(updateServer(url), http), running, bundledSequence);
        }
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
