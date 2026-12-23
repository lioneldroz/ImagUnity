package com.imagunity.release;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.KeyProtection;
import com.imagunity.directory.SignedDocument;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Mises à jour signées : outil de l'éditeur, et lanceur de la box.
 *
 * <pre>
 * Éditeur (poste hors ligne qui garde la clé) :
 *   cle-creer  --editeur &lt;nom&gt; --cles &lt;fichier&gt; [--sans-phrase]
 *   empreinte  --cle-publique &lt;fichier&gt;
 *   signer     --cles &lt;fichier&gt; --artefact &lt;jar&gt; --registre &lt;registre&gt; [--sortie &lt;manifeste&gt;]
 *              (version lue dans le jar, numéro suivant du registre, registre mis à jour ;
 *               sans registre : --version &lt;v&gt; --sequence &lt;n&gt;)
 *   verifier   --cle-publique &lt;fichier&gt; --manifeste &lt;fichier&gt; --artefact &lt;jar&gt;
 *
 * Box (au démarrage, avant le logiciel) :
 *   choisir    écrit sur la sortie standard « jar TAB version TAB n° » de la version à exécuter
 *
 * Box (mise à jour automatique, logiciel en marche) :
 *   telecharger  installe une version plus récente (dépôt, serveur) sans la démarrer ; écrit « nouvelle TAB n° »
 *                si une version plus récente que celle en marche est prête (redémarrer la box), sinon « a-jour TAB n° »
 * </pre>
 *
 * La phrase de passe de la clé de l'éditeur vient de {@code IMAGUNITY_PHRASE_EDITEUR}, sinon elle est demandée au
 * terminal (deux fois à la création).
 *
 * <p>{@code choisir} lit sa configuration dans l'environnement :
 * <ul>
 *   <li>{@code IMAGUNITY_RELEASE_KEY} : clé publique de l'éditeur ; sans elle, la vérification est désactivée et la
 *       version livrée avec l'image démarre telle quelle, avec un avertissement ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_CODE} : son empreinte courte, vérifiée hors bande (sinon, refus de démarrer) ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_DIR} (défaut {@code /data/mises-a-jour}) : versions installées et dépôt manuel ;</li>
 *   <li>{@code IMAGUNITY_RELEASE_BUNDLED} (défaut {@code /app/imagunity-box.jar}) : version livrée avec l'image ;</li>
 *   <li>{@code IMAGUNITY_UPDATE_URL} (facultatif) : serveur de mises à jour.</li>
 * </ul>
 */
public final class ReleaseTool {

    static final String PASSPHRASE = "IMAGUNITY_PHRASE_EDITEUR";
    private static final Set<String> FLAGS = Set.of("sans-phrase");
    /** Options de chaque commande. */
    private static final Map<String, Set<String>> COMMANDS = Map.of(
            "cle-creer", Set.of("editeur", "cles", "sans-phrase"),
            "empreinte", Set.of("cle-publique"),
            "signer", Set.of("cles", "artefact", "registre", "sortie", "version", "sequence", "produit"),
            "verifier", Set.of("cle-publique", "manifeste", "artefact", "produit"),
            "choisir", Set.of(),
            "telecharger", Set.of());

    /** Saisie masquée au terminal ; {@code null} si aucun terminal. */
    @FunctionalInterface
    interface Prompt {
        char[] ask(String label);
    }

    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final Map<String, String> environment;
    private final Prompt prompt;
    private final HttpClient http;

    ReleaseTool(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment, Prompt prompt,
                HttpClient http) {
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.environment = environment;
        this.prompt = prompt;
        this.http = http;
    }

    public static void main(String[] args) {
        java.io.Console console = System.console();
        Prompt prompt = console == null ? label -> null : label -> console.readPassword("%s : ", label);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        System.exit(new ReleaseTool(System.out, System.err, Clock.systemUTC(), System.getenv(), prompt, http)
                .run(args));
    }

    /** Exécute une commande ; renvoie le code de sortie (0 : succès, 1 : refus ou erreur, 2 : usage). */
    int run(String[] args) {
        if (args.length == 0) {
            return usage("Commande manquante");
        }
        Set<String> known = COMMANDS.get(args[0]);
        if (known == null) {
            return usage("Commande inconnue : " + args[0]);
        }
        Map<String, String> o;
        try {
            o = options(args, known);
        } catch (IllegalArgumentException e) {
            return usage(e.getMessage());
        }
        try {
            return switch (args[0]) {
                case "cle-creer" -> createKey(o);
                case "empreinte" -> fingerprint(o);
                case "signer" -> sign(o);
                case "verifier" -> verify(o);
                case "choisir" -> choose();
                case "telecharger" -> download();
                default -> throw new IllegalStateException("Commande sans traitement : " + args[0]);
            };
        } catch (MissingOptionException e) {
            return usage(e.getMessage());
        } catch (ReleaseException | DirectoryException | IllegalArgumentException | IOException e) {
            err.println("Erreur : " + e.getMessage());
            return 1;
        }
    }

    // --- Éditeur ---

    private int createKey(Map<String, String> o) throws IOException {
        String publisher = require(o, "editeur");
        Path keys = Path.of(require(o, "cles"));
        char[] passphrase;
        if (o.containsKey("sans-phrase")) {
            err.println("Attention : clé créée sans phrase de passe (déconseillé)");
            passphrase = null;
        } else {
            passphrase = passphrase(true);
            if (passphrase == null) {
                throw new MissingOptionException("Phrase de passe requise : " + PASSPHRASE
                        + ", saisie au terminal, ou --sans-phrase (déconseillé)");
            }
            KeyProtection.requireStrong(passphrase);
        }
        HybridKeyPair pair = HybridKeyPair.generate();
        KeyFiles.writePrivate(keys, pair, passphrase);
        Path publicFile = Path.of(keys + ".pub.json");
        PublisherKey.write(publicFile, publisher, pair.publicKey());
        out.println("Clé de signature des versions de « " + publisher + " » créée : " + keys
                + " (à garder hors ligne)");
        out.println("Clé publique, à installer dans les box : " + publicFile);
        out.println("Empreinte à communiquer hors bande : " + pair.publicKey().shortCode());
        return 0;
    }

    private int fingerprint(Map<String, String> o) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(require(o, "cle-publique")));
        out.println("Éditeur « " + key.publisher() + " » : " + key.key().shortCode());
        return 0;
    }

    private int sign(Map<String, String> o) throws IOException {
        Path keysFile = Path.of(require(o, "cles"));
        Path artifact = Path.of(require(o, "artefact"));
        String product = o.getOrDefault("produit", ReleaseManifest.BOX);
        String sha256 = ReleaseVerifier.sha256(artifact);
        String version;
        long sequence;
        Path registryFile = o.containsKey("registre") ? Path.of(o.get("registre")) : null;
        VersionRegistry registry = null;
        if (registryFile != null) {
            // Version lue dans l'artefact, numéro pris dans le registre : ni l'une ni l'autre ne se tape à la main.
            registry = VersionRegistry.read(registryFile);
            version = VersionRegistry.jarVersion(artifact).orElseThrow(() -> new ReleaseException(
                    "Artefact sans version (Implementation-Version absente de son manifeste)"));
            if (o.containsKey("version") && !o.get("version").equals(version)) {
                throw new ReleaseException("--version " + o.get("version") + " différente de la version de l'artefact ("
                        + version + ")");
            }
            sequence = registry.nextSequence();
            if (o.containsKey("sequence") && Long.parseLong(o.get("sequence")) != sequence) {
                throw new ReleaseException("--sequence " + o.get("sequence") + " différent du numéro suivant du registre ("
                        + sequence + ")");
            }
            registry.checkNew(product, version, sha256);
        } else {
            version = require(o, "version");
            sequence = Long.parseLong(require(o, "sequence"));
        }
        char[] passphrase = null;
        if (KeyFiles.isProtected(keysFile)) {
            passphrase = passphrase(false);
            if (passphrase == null) {
                throw new MissingOptionException("Clé protégée : phrase de passe dans " + PASSPHRASE
                        + " ou saisie au terminal");
            }
        } else {
            err.println("Attention : clé non protégée par phrase de passe (" + keysFile + ")");
        }
        HybridKeyPair keys = KeyFiles.readPrivate(keysFile, passphrase);
        ReleaseManifest manifest = new ReleaseManifest(com.imagunity.directory.Suite.ID, product, version, sequence,
                new ReleaseManifest.Artifact(artifact.getFileName().toString(), Files.size(artifact), sha256),
                clock.instant());
        Path output = Path.of(o.getOrDefault("sortie", artifact + ReleaseStore.MANIFEST_SUFFIX));
        // Le manifeste ne prend son nom qu'une fois le numéro inscrit : un registre non écrit laisserait sinon une
        // version signée dont le numéro serait attribué de nouveau.
        Path temporary = output.resolveSibling(output.getFileName() + ".nouveau");
        try {
            Files.writeString(temporary, manifest.sign(keys).toJson(), StandardCharsets.UTF_8);
            if (registry != null) {
                registry.with(new VersionRegistry.Entry(version, sequence, sha256, manifest.releasedAt()))
                        .write(registryFile);
            }
            Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        out.println("Version " + manifest.label() + " signée : " + output);
        if (registry != null) {
            out.println("Registre mis à jour : " + registryFile + " (à commiter)");
        }
        return 0;
    }

    private int verify(Map<String, String> o) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(require(o, "cle-publique")));
        SignedDocument document = SignedDocument.fromJson(Files.readString(Path.of(require(o, "manifeste")),
                StandardCharsets.UTF_8));
        ReleaseManifest manifest = new ReleaseVerifier(key.key(), o.getOrDefault("produit", ReleaseManifest.BOX))
                .verify(document, Path.of(require(o, "artefact")));
        out.println("Signature valide : version " + manifest.label() + " de « " + key.publisher() + " »");
        return 0;
    }

    // --- Box ---

    private int choose() throws IOException {
        Path bundled = Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_BUNDLED", "/app/imagunity-box.jar"));
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            err.println("Attention : vérification des mises à jour DÉSACTIVÉE (IMAGUNITY_RELEASE_KEY absent) : "
                    + "démarrage sur la version livrée avec l'image, sans vérification");
            out.println(bundled + "\tnon-verifiee\t0");
            return 0;
        }
        ReleaseStore store = store(keyFile);
        if (store == null) {
            return 1;
        }
        try {
            fetch(store, store.installed().map(ReleaseStore.Installed::sequence).orElse(0L), bundledSequence());
        } catch (InvalidUpdateUrlException e) {
            err.println("[mises à jour] " + e.getMessage()); // la box démarre sur ce qu'elle a
        }
        ReleaseStore.Choice choice = store.choose(bundled);
        out.println(choice.jar() + "\t" + choice.manifest().version() + "\t" + choice.manifest().sequence());
        return 0;
    }

    /**
     * Mise à jour automatique, la box en marche : importe le dépôt et interroge le serveur, sans rien démarrer ni
     * changer la version retenue comme exécutée. Le planificateur redémarre la box si une version plus récente est
     * prête ; c'est {@code choisir}, au démarrage, qui la revérifie et la retient.
     */
    private int download() throws IOException {
        String keyFile = environment.get("IMAGUNITY_RELEASE_KEY");
        if (keyFile == null || keyFile.isBlank()) {
            err.println("Erreur : vérification des mises à jour désactivée (IMAGUNITY_RELEASE_KEY absent) : "
                    + "pas de mise à jour automatique");
            return 1;
        }
        ReleaseStore store = store(keyFile);
        if (store == null) {
            return 1;
        }
        long running = store.installed().map(ReleaseStore.Installed::sequence).orElse(0L);
        long bundledSequence = bundledSequence();
        // Version retenue comme exécutée, mais plus disponible (supprimée au démarrage car altérée) : la box ne démarre
        // plus. Téléchargée de nouveau, elle impose un redémarrage, comme une version plus récente.
        boolean missing = running > 0 && store.highestInstalled() < running && bundledSequence < running;
        fetch(store, running, bundledSequence);
        long ready = store.highestInstalled();
        out.println(ready > running || (missing && ready == running) ? "nouvelle\t" + ready : "a-jour\t" + running);
        return 0;
    }

    /** Dépôt des versions, après vérification de l'empreinte de l'éditeur ; {@code null} si elle ne correspond pas. */
    private ReleaseStore store(String keyFile) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(keyFile));
        String actual = key.key().shortCode();
        if (!key.key().hasShortCode(environment.get("IMAGUNITY_RELEASE_CODE"))) {
            err.println("Erreur : empreinte de l'éditeur non confirmée : la clé installée a l'empreinte " + actual
                    + " ; après l'avoir vérifiée hors bande, la recopier dans IMAGUNITY_RELEASE_CODE");
            return null;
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

    /** Numéro de la version livrée avec l'image, d'après son manifeste ; 0 s'il est absent ou illisible. */
    private long bundledSequence() {
        Path manifest = Path.of(environment.getOrDefault("IMAGUNITY_RELEASE_BUNDLED", "/app/imagunity-box.jar")
                + ReleaseStore.MANIFEST_SUFFIX);
        try {
            return ReleaseManifest.parse(SignedDocument.fromJson(java.nio.file.Files.readString(manifest,
                    StandardCharsets.UTF_8))).sequence();
        } catch (IOException | RuntimeException e) {
            return 0; // pas de version livrée signée : choose la refuse de toute façon
        }
    }

    // --- Outils ---

    private char[] passphrase(boolean confirm) {
        String fromEnvironment = environment.get(PASSPHRASE);
        if (fromEnvironment != null && !fromEnvironment.isEmpty()) {
            return fromEnvironment.toCharArray();
        }
        char[] first = prompt.ask("Phrase de passe de la clé de l'éditeur");
        if (first == null || !confirm) {
            return first;
        }
        char[] second = prompt.ask("Phrase de passe de la clé de l'éditeur (confirmation)");
        if (second == null || !Arrays.equals(first, second)) {
            throw new IllegalArgumentException("Les deux saisies de la phrase de passe diffèrent");
        }
        return first;
    }

    private static Map<String, String> options(String[] args, Set<String> known) {
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("Argument inattendu : " + args[i]);
            }
            String name = args[i].substring(2);
            if (!known.contains(name)) {
                throw new IllegalArgumentException("Option inconnue pour " + args[0] + " : --" + name);
            }
            if (FLAGS.contains(name)) {
                options.put(name, "");
            } else if (i + 1 < args.length) {
                options.put(name, args[++i]);
            } else {
                throw new IllegalArgumentException("Valeur manquante pour --" + name);
            }
        }
        return options;
    }

    private static String require(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null) {
            throw new MissingOptionException("Option manquante : --" + name);
        }
        return value;
    }

    private int usage(String problem) {
        err.println(problem);
        err.println("""
                Usage :
                  cle-creer  --editeur <nom> --cles <fichier> [--sans-phrase]
                  empreinte  --cle-publique <fichier>
                  signer     --cles <fichier> --artefact <jar> --registre <registre-versions.json> [--sortie <manifeste>]
                             (sans registre : --version <v> --sequence <n>)
                  verifier   --cle-publique <fichier> --manifeste <fichier> --artefact <jar>
                  choisir    (box : configuration par IMAGUNITY_RELEASE_*)
                  telecharger (box en marche : installe une version plus récente, sans la démarrer)""");
        return 2;
    }

    /** Adresse du serveur de mises à jour mal écrite. */
    private static final class InvalidUpdateUrlException extends ReleaseException {

        InvalidUpdateUrlException(String message) {
            super(message);
        }
    }

    /** Option obligatoire absente. */
    private static final class MissingOptionException extends IllegalArgumentException {

        MissingOptionException(String message) {
            super(message);
        }
    }
}
