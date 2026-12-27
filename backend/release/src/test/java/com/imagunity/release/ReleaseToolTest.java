package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.crypto.KeyFiles;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReleaseToolTest {

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final Map<String, String> environment = new HashMap<>();
    private final Deque<String> typed = new ArrayDeque<>();

    @BeforeEach
    void setUp() {
        environment.put(PublisherCommands.PASSPHRASE, "phrase de l'éditeur de test");
    }

    private int run(String... args) {
        out.reset();
        err.reset();
        return new ReleaseTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC), environment,
                label -> typed.isEmpty() ? null : typed.poll().toCharArray(), HttpClient.newHttpClient()).run(args);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Choix écrit pour demarrer.sh et la surveillance. */
    private String choice() throws IOException {
        return Files.readString(dir.resolve("choix"));
    }

    private String errors() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private String p(String name) {
        return dir.resolve(name).toString();
    }

    private Path jar(String name, String content) throws IOException {
        return Files.writeString(Files.createDirectories(dir.resolve("artefacts")).resolve(name), content);
    }

    /** Clé de l'éditeur créée, empreinte épinglée dans l'environnement de la box. */
    private void publisher() {
        assertThat(run("cle-creer", "--editeur", "ImagUnity", "--cles", p("editeur.json"))).isZero();
        String code = output().replaceAll("(?s).*hors bande : ", "").strip();
        environment.put("IMAGUNITY_RELEASE_KEY", p("editeur.json.pub.json"));
        environment.put("IMAGUNITY_RELEASE_CODE", code.toLowerCase());
        environment.put("IMAGUNITY_RELEASE_DIR", p("data/mises-a-jour"));
    }

    private void sign(Path artifact, String version, long sequence, String output) {
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", artifact.toString(), "--version", version,
                "--sequence", Long.toString(sequence), "--sortie", output)).as(errors()).isZero();
    }

    /** Version livrée avec l'image : jar et manifeste côte à côte. */
    private Path bundled(String version, long sequence) throws IOException {
        Path jar = Files.writeString(Files.createDirectories(dir.resolve("app")).resolve("imagunity-box.jar"),
                "logiciel " + version);
        sign(jar, version, sequence, jar + ReleaseStore.MANIFEST_SUFFIX);
        environment.put("IMAGUNITY_RELEASE_BUNDLED", jar.toString());
        return jar;
    }

    /** Version déposée à la main dans le dépôt de la box. */
    private Path deposit(String content, String version, long sequence) throws IOException {
        Path depot = Files.createDirectories(dir.resolve("data/mises-a-jour/depot"));
        Path jar = Files.writeString(depot.resolve("imagunity-box-" + version + ".jar"), content);
        sign(jar, version, sequence, jar + ReleaseStore.MANIFEST_SUFFIX);
        return jar;
    }

    @Test
    void publisherSignsAndAnyoneVerifies() throws IOException {
        publisher();
        assertThat(output()).contains("Clé publique, à installer dans les box")
                .containsPattern("[A-Z2-7]{4}(-[A-Z2-7]{4}){5}");
        assertThat(KeyFiles.isProtected(dir.resolve("editeur.json"))).isTrue();
        assertThat(run("empreinte", "--cle-publique", p("editeur.json.pub.json"))).isZero();
        assertThat(output()).contains("Éditeur « ImagUnity »");

        Path jar = jar("imagunity-box.jar", "version 0.2.0");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", jar.toString(), "--version", "0.2.0",
                "--sequence", "2")).isZero();
        assertThat(output()).contains("0.2.0 (n° 2) signée");
        Path manifest = Path.of(jar + ReleaseStore.MANIFEST_SUFFIX);
        assertThat(run("verifier", "--cle-publique", p("editeur.json.pub.json"), "--manifeste", manifest.toString(),
                "--artefact", jar.toString())).isZero();
        assertThat(output()).contains("Signature valide : version 0.2.0 (n° 2)");

        Files.writeString(jar, "version 0.2.0, modifiée");
        assertThat(run("verifier", "--cle-publique", p("editeur.json.pub.json"), "--manifeste", manifest.toString(),
                "--artefact", jar.toString())).isEqualTo(1);
        assertThat(errors()).contains("Artefact différent du manifeste signé");
        Files.writeString(jar, "version 0.2.1");
        assertThat(run("verifier", "--cle-publique", p("editeur.json.pub.json"), "--manifeste", manifest.toString(),
                "--artefact", jar.toString())).isEqualTo(1);
        assertThat(errors()).contains("(empreinte)");

        assertThat(run("cle-creer", "--editeur", "Imposteur", "--cles", p("autre.json"))).isZero();
        Files.writeString(jar, "version 0.2.0");
        assertThat(run("verifier", "--cle-publique", p("autre.json.pub.json"), "--manifeste", manifest.toString(),
                "--artefact", jar.toString())).isEqualTo(1);
        assertThat(errors()).contains("non signé par la clé de l'éditeur");
        assertThat(run("verifier", "--cle-publique", p("editeur.json.pub.json"), "--manifeste", manifest.toString(),
                "--artefact", jar.toString(), "--produit", "autre-produit")).isEqualTo(1);
        assertThat(errors()).contains("autre produit");
    }

    @Test
    void publisherKeyNeedsAPassphraseOrAnExplicitChoice() throws IOException {
        environment.clear();
        assertThat(run("cle-creer", "--editeur", "E", "--cles", p("a.json"))).isEqualTo(2);
        typed.addAll(java.util.List.of("une phrase saisie", "une autre phrase"));
        assertThat(run("cle-creer", "--editeur", "E", "--cles", p("a.json"))).isEqualTo(1);
        assertThat(errors()).contains("diffèrent");
        typed.clear();
        typed.addAll(java.util.List.of("courte", "courte"));
        assertThat(run("cle-creer", "--editeur", "E", "--cles", p("b.json"))).isEqualTo(1);
        typed.clear();
        typed.addAll(java.util.List.of("une phrase saisie", "une phrase saisie"));
        assertThat(run("cle-creer", "--editeur", "E", "--cles", p("c.json"))).isZero();

        Path jar = jar("x.jar", "x");
        assertThat(run("signer", "--cles", p("c.json"), "--artefact", jar.toString(), "--version", "1",
                "--sequence", "1")).as("phrase manquante").isEqualTo(2);
        typed.add("une phrase saisie");
        assertThat(run("signer", "--cles", p("c.json"), "--artefact", jar.toString(), "--version", "1",
                "--sequence", "1")).isZero();

        assertThat(run("cle-creer", "--editeur", "E", "--cles", p("clair.json"), "--sans-phrase")).isZero();
        assertThat(errors()).contains("sans phrase de passe");
        assertThat(run("signer", "--cles", p("clair.json"), "--artefact", jar.toString(), "--version", "1",
                "--sequence", "1")).isZero();
        assertThat(errors()).contains("non protégée");
        assertThat(run("signer", "--cles", p("clair.json"), "--artefact", jar.toString(), "--version", "1 bis",
                "--sequence", "1")).isEqualTo(1);
        assertThat(errors()).contains("Version invalide");
    }

    @Test
    void usageErrors() {
        assertThat(run()).isEqualTo(2);
        assertThat(run("inconnue")).isEqualTo(2);
        assertThat(run("empreinte")).isEqualTo(2);
        assertThat(run("empreinte", "--cle-publique")).isEqualTo(2);
        assertThat(run("empreinte", "inattendu")).isEqualTo(2);
        assertThat(errors()).contains("Usage");
        assertThat(run("empreinte", "--cle-publique", p("absente.json"))).isEqualTo(1);
    }

    @Test
    void withoutPublisherKeyTheBundledVersionStartsWithAWarning() {
        environment.put("IMAGUNITY_RELEASE_BUNDLED", "/app/imagunity-box.jar");
        assertThat(run("choisir")).isZero();
        assertThat(output()).isEqualTo("/app/imagunity-box.jar\tnon-verifiee\t0\n");
        assertThat(errors()).contains("DÉSACTIVÉE");
    }

    @Test
    void unconfirmedPublisherKeyPreventsStarting() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        environment.put("IMAGUNITY_RELEASE_CODE", "AAAA-BBBB");
        assertThat(run("choisir")).isEqualTo(1);
        assertThat(errors()).contains("empreinte de l'éditeur non confirmée");
        environment.remove("IMAGUNITY_RELEASE_CODE");
        assertThat(run("choisir")).isEqualTo(1);
    }

    @Test
    void depositedVersionsAreVerifiedInstalledAndNeverRolledBack() throws IOException {
        publisher();
        Path image = bundled("0.1.0", 1);

        assertThat(run("choisir")).isZero();
        assertThat(output()).isEqualTo(image + "\t0.1.0\t1\n");
        assertThat(errors()).contains("Démarrage sur la version 0.1.0 (n° 1), livrée avec l'image");

        deposit("logiciel 0.2.0", "0.2.0", 2);
        assertThat(run("choisir")).isZero();
        Path installed = dir.resolve("data/mises-a-jour/versions/2/imagunity-box-0.2.0.jar");
        assertThat(output()).isEqualTo(installed + "\t0.2.0\t2\n");
        assertThat(errors()).contains("déposée : installée").contains("Passage à la version 0.2.0 (n° 2)");
        assertThat(dir.resolve("data/mises-a-jour/depot/imagunity-box-0.2.0.jar")).doesNotExist();

        // Version déposée altérée après signature : refusée, mise de côté ; la box reste sur la n° 2.
        Path tampered = deposit("logiciel 0.3.0", "0.3.0", 3);
        Files.writeString(tampered, "logiciel 0.3.0, piégé");
        assertThat(run("choisir")).isZero();
        assertThat(output()).startsWith(installed.toString());
        assertThat(errors()).contains("Version déposée refusée").contains("Artefact différent");
        assertThat(dir.resolve("data/mises-a-jour/depot/refusees/imagunity-box-0.3.0.jar")).exists();

        // Version installée altérée sur le disque : écartée ; seule reste la version de l'image, plus ancienne.
        Files.writeString(installed, "logiciel 0.2.0, piégé");
        assertThat(run("choisir")).isEqualTo(1);
        assertThat(errors()).contains("écartée").contains("Retour en arrière refusé").contains("n° 2");
    }

    @Test
    void aVersionOnTrialIsConfirmedOrRejectedByCommand() throws IOException {
        assertThat(run("confirmer", "--numero", "2")).as("sans clé de l'éditeur").isEqualTo(1);
        publisher();
        Path image = bundled("0.1.0", 1);
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        environment.put("IMAGUNITY_DATA_DIR", p("base"));
        Files.writeString(Files.createDirectories(dir.resolve("base")).resolve("imagunity.mv.db"), "avant");

        assertThat(run("choisir", "--essai")).isZero();
        assertThat(choice()).isEqualTo(image + "\t0.1.0\t1\t1\t0\t-\n");

        deposit("logiciel 0.2.0", "0.2.0", 2);
        assertThat(run("telecharger")).isZero();
        assertThat(output()).isEqualTo("nouvelle\t2\n");
        assertThat(run("choisir", "--essai")).isZero();
        assertThat(choice()).endsWith("\t0.2.0\t2\t1\t0\t-\n");
        assertThat(run("preparer-base", "--numero", "2", "--confirmee", "1")).isZero();
        Files.writeString(dir.resolve("base/imagunity.mv.db"), "pendant");

        assertThat(run("ecarter", "--numero", "2")).as(errors()).isZero();
        assertThat(run("choisir", "--essai")).isZero();
        assertThat(choice()).isEqualTo(image + "\t0.1.0\t1\t1\t2\t0.2.0\n");
        assertThat(run("preparer-base", "--numero", "1", "--confirmee", "1")).isZero();
        assertThat(dir.resolve("base/imagunity.mv.db")).hasContent("avant");
        assertThat(run("telecharger")).isZero();
        assertThat(output()).as("version écartée : pas de nouvel essai chaque nuit").isEqualTo("a-jour\t1\n");

        deposit("logiciel 0.3.0", "0.3.0", 3);
        assertThat(run("choisir", "--essai")).isZero();
        assertThat(run("confirmer", "--numero", "3")).as(errors()).isZero();
        assertThat(run("ecarter", "--numero", "3")).isEqualTo(1);
        assertThat(errors()).contains("déjà confirmée");
        assertThat(run("choisir", "--essai")).isZero();
        assertThat(choice()).endsWith("\t0.3.0\t3\t3\t0\t-\n");

        environment.remove("IMAGUNITY_DATA_DIR");
        assertThat(run("preparer-base", "--numero", "3", "--confirmee", "3")).isEqualTo(1);
        assertThat(run("ecarter", "--numero", "trois")).isEqualTo(2);
    }

    /** Serveur de mises à jour : les fichiers de ce dossier, 404 pour les autres. */
    private static HttpServer serve(Path site) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Path file = site.resolve(exchange.getRequestURI().getPath().substring(1));
            byte[] body = Files.exists(file) ? Files.readAllBytes(file) : new byte[0];
            exchange.sendResponseHeaders(Files.exists(file) ? 200 : 404, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void theBoxWaitsForItsWaveOfTheDeployment() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        Path jar = jar("imagunity-box-0.2.0.jar", "logiciel 0.2.0");
        sign(jar, "0.2.0", 2, jar.resolveSibling("latest.json").toString());
        Path rollout = jar.resolveSibling("deploiement.json");
        HttpServer server = serve(jar.getParent());
        try {
            assertThat(run("choisir")).isZero();
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            for (String waiting : new String[] {"{\"sequence\":2,\"percentage\":0}",
                "{\"sequence\":2,\"percentage\":100,\"paused\":true}", "{\"sequence\":1,\"percentage\":100}", "{"}) {
                Files.writeString(rollout, waiting);
                assertThat(run("telecharger")).isZero();
                assertThat(output()).as(waiting).isEqualTo("a-jour\t1\n");
            }
            assertThat(errors()).as("illisible : la box attend").contains("Déploiement illisible");

            Files.writeString(rollout, "{\"sequence\":2,\"percentage\":100,\"paused\":false}");
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("nouvelle\t2\n");

            // Version confirmée, puis altérée sur le disque : reprise même si le déploiement est suspendu.
            environment.remove("IMAGUNITY_UPDATE_URL");
            assertThat(run("choisir")).isZero();
            Files.writeString(dir.resolve("data/mises-a-jour/versions/2/imagunity-box-0.2.0.jar"), "altéré");
            assertThat(run("choisir")).isEqualTo(1);
            Files.writeString(rollout, "{\"sequence\":2,\"percentage\":0,\"paused\":true}");
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("nouvelle\t2\n");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRejectedVersionIsNotDownloadedAgain() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        assertThat(run("choisir", "--essai")).isZero();
        Path jar = jar("imagunity-box-0.2.0.jar", "logiciel 0.2.0");
        sign(jar, "0.2.0", 2, jar.resolveSibling("latest.json").toString());
        HttpServer server = serve(jar.getParent());
        try {
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("nouvelle\t2\n");
            assertThat(run("ecarter", "--numero", "2")).isZero();
            environment.remove("IMAGUNITY_UPDATE_URL");
            assertThat(run("choisir", "--essai")).isZero();
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("a-jour\t1\n");
            assertThat(errors()).contains("0.2.0 (n° 2) écartée par cette box");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void imageWithoutAnySignedVersionDoesNotStart() throws IOException {
        publisher();
        Path jar = Files.writeString(Files.createDirectories(dir.resolve("app")).resolve("imagunity-box.jar"), "x");
        environment.put("IMAGUNITY_RELEASE_BUNDLED", jar.toString());

        assertThat(run("choisir")).isEqualTo(1);
        assertThat(errors()).contains("non signée").contains("Aucune version signée valide");
    }

    @Test
    void newerVersionsAreDownloadedFromTheUpdateServer() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        Path site = Files.createDirectories(dir.resolve("site"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Path file = site.resolve(exchange.getRequestURI().getPath().replaceFirst("^/box/", ""));
            byte[] body = Files.isRegularFile(file) ? Files.readAllBytes(file) : new byte[0];
            exchange.sendResponseHeaders(Files.isRegularFile(file) ? 200 : 404, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/box/");

            assertThat(run("choisir")).as("rien de publié").isZero();
            assertThat(errors()).contains("HTTP 404");

            Path jar = Files.writeString(site.resolve("imagunity-box-0.4.0.jar"), "logiciel 0.4.0");
            sign(jar, "0.4.0", 4, site.resolve("latest.json").toString());
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("0.4.0 (n° 4) téléchargée : installée");
            assertThat(output()).endsWith("\t0.4.0\t4\n");

            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("pas de version plus récente");

            Path next = Files.writeString(site.resolve("imagunity-box-0.5.0.jar"), "logiciel 0.5.0");
            sign(next, "0.5.0", 5, site.resolve("latest.json").toString());
            Files.writeString(next, "logiciel 0.5.X");
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("Mise à jour par le serveur impossible").contains("Artefact différent");
            assertThat(output()).endsWith("\t0.4.0\t4\n");
            Files.writeString(next, "logiciel 0.5.0, piégé sur le serveur");
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("plus long que la taille signée");
            Files.writeString(next, "logiciel");
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("tronqué");
            assertThat(dir.resolve("data/mises-a-jour/telechargement/imagunity-box-0.5.0.jar")).doesNotExist();

            Files.delete(next);
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("HTTP 404 pour imagunity-box-0.5.0.jar");

            Files.writeString(site.resolve("latest.json"), "x".repeat(UpdateServer.MAX_MANIFEST + 1));
            assertThat(run("choisir")).isZero();
            assertThat(errors()).contains("latest.json trop long");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRunningBoxDownloadsANewerVersionWithoutStartingIt() throws IOException {
        environment.remove("IMAGUNITY_RELEASE_KEY");
        assertThat(run("telecharger")).as("sans clé de l'éditeur").isEqualTo(1);
        assertThat(errors()).contains("pas de mise à jour automatique");

        publisher();
        Path image = bundled("0.1.0", 1);
        assertThat(run("choisir")).isZero();
        assertThat(run("telecharger")).isZero();
        assertThat(output()).isEqualTo("a-jour\t1\n");

        deposit("logiciel 0.2.0", "0.2.0", 2);
        assertThat(run("telecharger")).isZero();
        assertThat(output()).as("version prête, box à redémarrer").isEqualTo("nouvelle\t2\n");
        assertThat(run("telecharger")).isZero();
        assertThat(output()).as("toujours pas démarrée").isEqualTo("nouvelle\t2\n");
        assertThat(run("choisir")).isZero();
        assertThat(output()).endsWith("\t0.2.0\t2\n");
        assertThat(run("telecharger")).isZero();
        assertThat(output()).isEqualTo("a-jour\t2\n");

        environment.put("IMAGUNITY_RELEASE_CODE", "AAAA-BBBB");
        assertThat(run("telecharger")).isEqualTo(1);
        assertThat(image).exists();
    }

    @Test
    void theRunningVersionIsDownloadedAgainWhenItWasRemovedAsCorrupted() throws IOException {
        publisher();
        Path image = bundled("0.1.0", 1);
        Path site = Files.createDirectories(dir.resolve("site"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Path file = site.resolve(exchange.getRequestURI().getPath().replaceFirst("^/box/", ""));
            byte[] body = Files.isRegularFile(file) ? Files.readAllBytes(file) : new byte[0];
            exchange.sendResponseHeaders(Files.isRegularFile(file) ? 200 : 404, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/box/");
            // Serveur qui publie la version livrée avec l'image : rien à télécharger.
            sign(image, "0.1.0", 1, site.resolve("latest.json").toString());
            Files.copy(image, site.resolve(image.getFileName()));
            assertThat(run("telecharger")).isZero();
            assertThat(errors()).contains("pas de version plus récente");
            assertThat(dir.resolve("data/mises-a-jour/versions")).as("version livrée non retéléchargée")
                    .doesNotExist();

            Path jar = Files.writeString(site.resolve("imagunity-box-0.2.0.jar"), "logiciel 0.2.0");
            sign(jar, "0.2.0", 2, site.resolve("latest.json").toString());
            assertThat(run("choisir")).isZero();
            assertThat(output()).endsWith("\t0.2.0\t2\n");

            // Jar installé altéré (disque, manipulation) : écarté au démarrage, qui refuse le retour à la n° 1.
            Files.writeString(dir.resolve("data/mises-a-jour/versions/2/imagunity-box-0.2.0.jar"), "altéré");
            environment.remove("IMAGUNITY_UPDATE_URL"); // démarrage sans réseau, comme sous systemd
            assertThat(run("choisir")).isEqualTo(1);
            assertThat(errors()).contains("Retour en arrière refusé");

            // La mise à jour de la nuit télécharge de nouveau la n° 2 et demande le redémarrage.
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/box/");
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("nouvelle\t2\n");
            assertThat(run("choisir")).isZero();
            assertThat(output()).endsWith("\t0.2.0\t2\n");
            assertThat(run("telecharger")).isZero();
            assertThat(output()).isEqualTo("a-jour\t2\n");
        } finally {
            server.stop(0);
        }
    }

    /** Jar minimal portant (ou non) une version dans son manifeste, comme le jar de la box. */
    static Path jarWithVersion(Path file, String version) throws IOException {
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        if (version != null) {
            manifest.getMainAttributes().put(java.util.jar.Attributes.Name.IMPLEMENTATION_VERSION, version);
        }
        Files.createDirectories(file.getParent());
        try (java.util.jar.JarOutputStream jar = new java.util.jar.JarOutputStream(Files.newOutputStream(file),
                manifest)) {
            jar.putNextEntry(new java.util.jar.JarEntry("contenu.txt"));
            jar.write(("logiciel " + version + " " + file.getFileName()).getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    @Test
    void theRegistryGivesTheNumberAndTheJarGivesTheVersion() throws IOException {
        publisher();
        Path registry = dir.resolve("registre-versions.json");
        Files.writeString(registry, "{\"product\":\"imagunity-box\",\"firstSequence\":30,\"note\":\"essais\","
                + "\"versions\":[]}");
        Path first = jarWithVersion(dir.resolve("v1/imagunity-box.jar"), "0.15.0");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", first.toString(), "--registre",
                registry.toString())).as(errors()).isZero();
        assertThat(output()).contains("Version 0.15.0 (n° 30) signée").contains("Registre mis à jour");
        assertThat(run("verifier", "--cle-publique", p("editeur.json.pub.json"), "--manifeste",
                first + ReleaseStore.MANIFEST_SUFFIX, "--artefact", first.toString())).isZero();
        VersionRegistry written = VersionRegistry.read(registry);
        assertThat(written.versions()).singleElement().satisfies(e -> {
            assertThat(e.version()).isEqualTo("0.15.0");
            assertThat(e.sequence()).isEqualTo(30);
            assertThat(e.sha256()).isEqualTo(ReleaseVerifier.sha256(first));
        });

        Path second = jarWithVersion(dir.resolve("v2/imagunity-box.jar"), "0.15.1");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", second.toString(), "--registre",
                registry.toString(), "--version", "0.15.1", "--sequence", "31")).as(errors()).isZero();
        assertThat(output()).contains("(n° 31)");

        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", second.toString(), "--registre",
                registry.toString())).isEqualTo(1);
        assertThat(errors()).contains("déjà signée");
        Path third = jarWithVersion(dir.resolve("v3/imagunity-box.jar"), "0.16.0");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", third.toString(), "--registre",
                registry.toString(), "--version", "0.16.1")).isEqualTo(1);
        assertThat(errors()).contains("différente de la version de l'artefact");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", third.toString(), "--registre",
                registry.toString(), "--sequence", "40")).isEqualTo(1);
        assertThat(errors()).contains("numéro suivant du registre (32)");
        Path snapshot = jarWithVersion(dir.resolve("v4/imagunity-box.jar"), "0.17.0-SNAPSHOT");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", snapshot.toString(), "--registre",
                registry.toString())).isEqualTo(1);
        assertThat(errors()).contains("non livrable");
        Path noVersion = jarWithVersion(dir.resolve("v5/imagunity-box.jar"), null);
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", noVersion.toString(), "--registre",
                registry.toString())).isEqualTo(1);
        assertThat(errors()).contains("Implementation-Version");
        assertThat(VersionRegistry.read(registry).versions()).as("refus : registre inchangé").hasSize(2);
        assertThat(third + ReleaseStore.MANIFEST_SUFFIX).as("refus : rien de signé").satisfies(
                f -> assertThat(Path.of(f)).doesNotExist());
    }

    @Test
    void anInvalidUpdateAddressDoesNotPreventStarting() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        environment.put("IMAGUNITY_UPDATE_URL", "https://maj.exemple.org/ box");

        assertThat(run("choisir")).isZero();
        assertThat(output()).endsWith("\t0.1.0\t1\n");
        assertThat(errors()).contains("IMAGUNITY_UPDATE_URL invalide");

        assertThat(run("telecharger")).as("la mise à jour de la nuit, elle, échoue et le signale").isEqualTo(1);
        assertThat(errors()).contains("IMAGUNITY_UPDATE_URL invalide");
    }

    @Test
    void nothingIsSignedWhenTheRegistryCannotBeWritten() throws IOException {
        publisher();
        Path registry = Files.writeString(dir.resolve("registre-versions.json"),
                "{\"product\":\"imagunity-box\",\"firstSequence\":30}");
        Files.createDirectories(dir.resolve("registre-versions.json.nouveau/occupe"));
        Path jar = jarWithVersion(dir.resolve("v1/imagunity-box.jar"), "0.15.0");

        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", jar.toString(), "--registre",
                registry.toString())).isEqualTo(1);

        assertThat(output()).doesNotContain("signée");
        try (var files = Files.list(jar.getParent())) {
            assertThat(files).as("aucun manifeste, même provisoire").containsExactly(jar);
        }
        assertThat(VersionRegistry.read(registry).versions()).isEmpty();
    }

    @Test
    void unknownOptionsAreRefused() throws IOException {
        publisher();
        Path jar = jar("x.jar", "x");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", jar.toString(), "--version", "1",
                "--sequence", "1", "--sorti", p("ailleurs"))).isEqualTo(2);
        assertThat(errors()).contains("Option inconnue pour signer : --sorti");
        assertThat(Path.of(jar + ReleaseStore.MANIFEST_SUFFIX)).doesNotExist();
        assertThat(run("choisir", "--sans-phrase")).isEqualTo(2);
    }

    @Test
    void theCommandsOfTheServicesNeedTheirSettings() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        assertThat(run("choisir", "--essai")).isEqualTo(1);
        assertThat(errors()).contains("RUNTIME_DIRECTORY absent");
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        environment.put("IMAGUNITY_MAJ_ATTENTE", "dix");
        assertThat(run("surveiller")).isEqualTo(1);
        assertThat(errors()).contains("IMAGUNITY_MAJ_ATTENTE invalide");
        environment.put("IMAGUNITY_HTTP_PORT", "0x50");
        assertThat(run("mettre-a-jour")).isEqualTo(1);
        assertThat(errors()).contains("IMAGUNITY_HTTP_PORT invalide");
    }

    @Test
    void theServicesFollowTheBoxThroughATrial() throws IOException {
        publisher();
        bundled("0.1.0", 1);
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        environment.put("IMAGUNITY_CHOIX", p("choix"));
        environment.put("IMAGUNITY_MAJ_PAUSE", "0");
        assertThat(run("choisir", "--essai")).isZero();
        deposit("logiciel 0.2.0", "0.2.0", 2);
        assertThat(run("telecharger")).isZero();
        assertThat(run("choisir", "--essai")).isZero();

        HttpServer box = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        box.createContext("/actuator/health", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        box.start();
        try {
            environment.put("IMAGUNITY_HTTP_PORT", Integer.toString(box.getAddress().getPort()));
            assertThat(run("surveiller")).as(errors()).isZero();
            assertThat(output()).contains("en bonne santé sur la version n° 2");
            assertThat(run("mettre-a-jour")).isZero();
            assertThat(output()).contains("Box à jour (n° 2), en bonne santé");
            assertThat(run("ecarter", "--numero", "2")).as("confirmée par la surveillance").isEqualTo(1);
        } finally {
            box.stop(0);
        }
    }

    /** Lanceur installé : un vrai programme, dans son propre processus, qui note ses appels et sort avec ce code. */
    private Path launcherJar(String name, String body) throws IOException, InterruptedException {
        Path source = Files.writeString(Files.createDirectories(dir.resolve(name)).resolve("Lanceur.java"),
                "public class Lanceur { public static void main(String[] a) throws Exception { " + body + " } }");
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        assertThat(new ProcessBuilder(bin.resolve("javac").toString(), "-d", source.getParent().toString(),
                source.toString()).inheritIO().start().waitFor()).isZero();
        Path jar = Files.createDirectories(dir.resolve("artefacts")).resolve(name + ".jar");
        assertThat(new ProcessBuilder(bin.resolve("jar").toString(), "--create", "--file", jar.toString(),
                "--main-class", "Lanceur", "-C", source.getParent().toString(), "Lanceur.class").inheritIO().start()
                .waitFor()).isZero();
        return jar;
    }

    @Test
    void theBootstrapRunsASignedLauncherInItsOwnProcess() throws Exception {
        publisher();
        bundled("0.1.0", 1);
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        environment.put("IMAGUNITY_CHOIX", p("choix"));
        environment.put("IMAGUNITY_RELEASE_LAUNCHER", p("opt/imagunity-release.jar"));
        environment.put("IMAGUNITY_JAVA_OPTS", "-Dessai=oui  -Xmx32m");
        assertThat(run("amorcer", "choisir", "--essai")).as(errors()).isZero();
        assertThat(choice()).contains("\t0.1.0\t1\t1\t");
        assertThat(run("amorcer", "signer")).as("commande étrangère").isEqualTo(2);
        assertThat(run("amorcer")).isEqualTo(2);

        String log = p("appels").replace("\\", "/");
        Path jar = launcherJar("lanceur", "java.nio.file.Files.writeString(java.nio.file.Path.of(\"" + log
                + "\"), String.join(\" \", a) + System.getProperty(\"essai\")); System.exit(7);");
        Path depot = Files.createDirectories(dir.resolve("data/mises-a-jour/lanceur/depot"));
        Files.copy(jar, depot.resolve("lanceur.jar"));
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", depot.resolve("lanceur.jar").toString(),
                "--version", "1.0", "--sequence", "1", "--produit", ReleaseManifest.LAUNCHER)).isZero();
        assertThat(run("amorcer", "choisir", "--essai")).as("la box démarre quand même").isZero();
        assertThat(Files.readString(dir.resolve("appels"))).isEqualTo("choisir --essaioui");
        assertThat(errors()).contains("Lanceur 1.0 (n° 1)".replace("Lanceur", "lanceur"), "écartée");
        assertThat(choice()).contains("\t0.1.0\t1\t1\t");

        environment.put("IMAGUNITY_RELEASE_KEY", "");
        assertThat(run("amorcer", "choisir", "--essai")).as("vérification désactivée").isZero();
        assertThat(choice()).contains("non-verifiee");
    }

    @Test
    void aFrozenLauncherIsKilled() throws Exception {
        Path jar = launcherJar("fige", "Thread.sleep(60_000);");
        LauncherProcess process = new LauncherProcess(command -> 5, null);
        LauncherStore.Launcher launcher = new LauncherStore.Launcher(1, "1.0", jar);
        assertThat(process.run(launcher, java.time.Duration.ofMillis(500), "surveiller")).isEqualTo(Bootstrap.TIMEOUT);
        assertThat(process.run(new LauncherStore.Launcher(0, "d'origine", null), null, "surveiller")).isEqualTo(5);
    }

    @Test
    void theServerIsReadWithoutInstallingAnything() throws Exception {
        publisher();
        assertThat(run("interroger")).as("sans serveur").isEqualTo(1);
        Path site = Files.createDirectories(dir.resolve("site"));
        HttpServer server = serve(site);
        try {
            environment.put("IMAGUNITY_UPDATE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(run("interroger")).as("rien de publié").isEqualTo(1);
            Path box = Files.writeString(site.resolve("box.jar"), "box");
            sign(box, "0.2.0", 2, site.resolve("latest.json").toString());
            assertThat(run("interroger", "--complet")).isZero();
            Path launcher = Files.writeString(Files.createDirectories(site.resolve("lanceur")).resolve("lanceur.jar"),
                    "lanceur");
            assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", launcher.toString(), "--version", "1.0",
                    "--sequence", "1", "--produit", ReleaseManifest.LAUNCHER, "--sortie",
                    site.resolve("lanceur/latest.json").toString())).isZero();
            assertThat(run("interroger", "--complet")).isZero();
            assertThat(errors()).contains("imagunity-box 0.2.0 (n° 2)", "imagunity-lanceur 1.0 (n° 1)");
            Files.writeString(launcher, "altéré!");
            assertThat(run("interroger")).as("manifestes seulement").isZero();
            assertThat(run("interroger", "--complet")).isEqualTo(1);
            assertThat(dir.resolve("data/mises-a-jour/versions")).doesNotExist();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theNightlySearchPutsTheLauncherFirst() throws Exception {
        publisher();
        bundled("0.1.0", 1);
        environment.put("RUNTIME_DIRECTORY", dir.toString());
        environment.put("IMAGUNITY_RELEASE_LAUNCHER", p("opt/imagunity-release.jar"));
        environment.put("IMAGUNITY_MAJ_CALME", "0");
        assertThat(run("choisir", "--essai")).isZero();
        deposit("logiciel 0.2.0", "0.2.0", 2);
        Path depot = Files.createDirectories(dir.resolve("data/mises-a-jour/lanceur/depot"));
        Path launcher = Files.writeString(depot.resolve("lanceur.jar"), "lanceur");
        assertThat(run("signer", "--cles", p("editeur.json"), "--artefact", launcher.toString(), "--version", "1.0",
                "--sequence", "1", "--produit", ReleaseManifest.LAUNCHER)).isZero();
        Path health = Files.createDirectories(dir.resolve("box/actuator"));
        Files.writeString(health.resolve("health"), "{\"status\":\"UP\"}");
        HttpServer box = serve(dir.resolve("box"));
        try {
            environment.put("IMAGUNITY_HTTP_PORT", Integer.toString(box.getAddress().getPort()));
            run("mettre-a-jour"); // le redémarrage échoue ici : pas de service imagunity-box
            assertThat(output()).contains("prête : Lanceur n° 1").doesNotContain("Version n° 2");
            assertThat(dir.resolve("data/mises-a-jour/depot")).as("la box attend").isNotEmptyDirectory();
        } finally {
            box.stop(0);
        }
        run("mettre-a-jour");
        assertThat(output()).as("box en panne : sa correction d'abord").contains("prête : Version n° 2");
    }
}
