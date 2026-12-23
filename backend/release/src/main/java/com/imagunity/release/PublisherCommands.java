package com.imagunity.release;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.KeyProtection;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.Suite;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.Arrays;
import java.util.Map;

/** Commandes de l'éditeur, sur le poste hors ligne qui garde la clé : créer la clé, signer, vérifier. */
final class PublisherCommands {

    static final String PASSPHRASE = "IMAGUNITY_PHRASE_EDITEUR";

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

    PublisherCommands(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment, Prompt prompt) {
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.environment = environment;
        this.prompt = prompt;
    }

    void createKey(Options options) throws IOException {
        String publisher = options.require("editeur");
        Path keys = Path.of(options.require("cles"));
        char[] passphrase;
        if (options.has("sans-phrase")) {
            err.println("Attention : clé créée sans phrase de passe (déconseillé)");
            passphrase = null;
        } else {
            passphrase = passphrase(true);
            if (passphrase == null) {
                throw new Options.UsageException("Phrase de passe requise : " + PASSPHRASE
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
    }

    void fingerprint(Options options) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(options.require("cle-publique")));
        out.println("Éditeur « " + key.publisher() + " » : " + key.key().shortCode());
    }

    void sign(Options options) throws IOException {
        Path keysFile = Path.of(options.require("cles"));
        Path artifact = Path.of(options.require("artefact"));
        String product = options.get("produit", ReleaseManifest.BOX);
        String sha256 = ReleaseVerifier.sha256(artifact);
        Path registryFile = options.has("registre") ? Path.of(options.require("registre")) : null;
        VersionRegistry registry = registryFile == null ? null : VersionRegistry.read(registryFile);
        String version;
        long sequence;
        if (registry == null) {
            version = options.require("version");
            sequence = Long.parseLong(options.require("sequence"));
        } else {
            // Version lue dans l'artefact, numéro pris dans le registre : ni l'une ni l'autre ne se tape à la main.
            version = VersionRegistry.jarVersion(artifact).orElseThrow(() -> new ReleaseException(
                    "Artefact sans version (Implementation-Version absente de son manifeste)"));
            sequence = registry.nextSequence();
            checkTyped(options, version, sequence);
            registry.checkNew(product, version, sha256);
        }
        HybridKeyPair keys = readKeys(keysFile);
        ReleaseManifest manifest = new ReleaseManifest(Suite.ID, product, version, sequence,
                new ReleaseManifest.Artifact(artifact.getFileName().toString(), Files.size(artifact), sha256),
                clock.instant());
        Path output = Path.of(options.get("sortie", artifact + ReleaseStore.MANIFEST_SUFFIX));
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
    }

    void verify(Options options) throws IOException {
        PublisherKey key = PublisherKey.read(Path.of(options.require("cle-publique")));
        SignedDocument document = SignedDocument.fromJson(Files.readString(Path.of(options.require("manifeste")),
                StandardCharsets.UTF_8));
        ReleaseManifest manifest = new ReleaseVerifier(key.key(), options.get("produit", ReleaseManifest.BOX))
                .verify(document, Path.of(options.require("artefact")));
        out.println("Signature valide : version " + manifest.label() + " de « " + key.publisher() + " »");
    }

    /** La version et le numéro, s'ils sont tout de même tapés, doivent être ceux de l'artefact et du registre. */
    private static void checkTyped(Options options, String version, long sequence) {
        String typedVersion = options.get("version", version);
        if (!typedVersion.equals(version)) {
            throw new ReleaseException("--version " + typedVersion + " différente de la version de l'artefact ("
                    + version + ")");
        }
        String typedSequence = options.get("sequence", Long.toString(sequence));
        if (Long.parseLong(typedSequence) != sequence) {
            throw new ReleaseException("--sequence " + typedSequence + " différent du numéro suivant du registre ("
                    + sequence + ")");
        }
    }

    private HybridKeyPair readKeys(Path file) throws IOException {
        if (!KeyFiles.isProtected(file)) {
            err.println("Attention : clé non protégée par phrase de passe (" + file + ")");
            return KeyFiles.readPrivate(file, null);
        }
        char[] passphrase = passphrase(false);
        if (passphrase == null) {
            throw new Options.UsageException("Clé protégée : phrase de passe dans " + PASSPHRASE
                    + " ou saisie au terminal");
        }
        return KeyFiles.readPrivate(file, passphrase);
    }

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
}
