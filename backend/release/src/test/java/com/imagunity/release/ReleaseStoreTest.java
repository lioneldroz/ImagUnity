package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class ReleaseStoreTest {

    private static final HybridKeyPair PUBLISHER = HybridKeyPair.generate();
    private static final Instant NOW = Instant.parse("2026-11-12T10:00:00Z");

    @TempDir
    Path dir;

    private final List<String> messages = new ArrayList<>();

    private ReleaseStore store() {
        return new ReleaseStore(dir.resolve("maj"), new ReleaseVerifier(PUBLISHER.publicKey(), ReleaseManifest.BOX),
                Clock.fixed(NOW, ZoneOffset.UTC), messages::add);
    }

    private static SignedDocument manifest(Path jar, String version, long sequence) throws IOException {
        return new ReleaseManifest(Suite.ID, ReleaseManifest.BOX, version, sequence,
                new ReleaseManifest.Artifact(jar.getFileName().toString(), Files.size(jar),
                        ReleaseVerifier.sha256(jar)), NOW).sign(PUBLISHER);
    }

    /** Version installée à la main dans {@code versions/<dossier>}. */
    private Path installed(String folder, String version, long sequence) throws IOException {
        Path target = Files.createDirectories(dir.resolve("maj/versions/" + folder));
        Path jar = Files.writeString(target.resolve("box.jar"), "logiciel " + version);
        Files.writeString(target.resolve("manifeste.json"), manifest(jar, version, sequence).toJson());
        return jar;
    }

    @Test
    void olderVersionsArePrunedAndInvalidFoldersIgnored() throws IOException {
        installed("1", "0.1.0", 1);
        Path latest = installed("3", "0.3.0", 3);
        installed("7", "0.7.0", 8); // dossier qui ne correspond pas au numéro signé
        Files.createDirectories(dir.resolve("maj/versions/pas-un-numero"));
        Files.writeString(Files.createDirectories(dir.resolve("maj/versions/9")).resolve("manifeste.json"), "{}");

        ReleaseStore.Choice choice = store().choose(dir.resolve("absent.jar"));

        assertThat(choice.jar()).isEqualTo(latest);
        assertThat(choice.manifest().label()).isEqualTo("0.3.0 (n° 3)");
        assertThat(dir.resolve("maj/versions/1")).doesNotExist();
        assertThat(messages).anyMatch(m -> m.contains("7 écartée") && m.contains("Numéro différent"))
                .anyMatch(m -> m.contains("9 écartée"));
        assertThat(dir.resolve("maj/versions/7")).as("version invalide supprimée, à télécharger de nouveau")
                .doesNotExist();
        assertThat(dir.resolve("maj/versions/9")).doesNotExist();
        assertThat(store().highestInstalled()).isEqualTo(3);
        assertThat(store().installed()).get().extracting(ReleaseStore.Installed::sequence).isEqualTo(3L);

        // Même version au redémarrage : état inchangé.
        messages.clear();
        store().choose(dir.resolve("absent.jar"));
        assertThat(messages).noneMatch(m -> m.startsWith("Passage"));
    }

    @Test
    void depositedPiecesAreChecked() throws IOException {
        Path depot = Files.createDirectories(dir.resolve("maj/depot"));
        Path jar = Files.writeString(depot.resolve("box.jar"), "logiciel");
        Path other = Files.writeString(dir.resolve("autre.jar"), "logiciel");
        Files.writeString(depot.resolve("box.jar" + ReleaseStore.MANIFEST_SUFFIX),
                manifest(other, "0.2.0", 2).toJson());
        Files.writeString(depot.resolve("orphelin.jar" + ReleaseStore.MANIFEST_SUFFIX), "pas du json");
        Files.writeString(depot.resolve("notes.txt"), "ignoré");

        store().importDepot();

        assertThat(messages).anyMatch(m -> m.contains("autre artefact")).anyMatch(m -> m.contains("orphelin.jar"));
        assertThat(depot.resolve("refusees/box.jar")).exists();
        assertThat(depot.resolve("notes.txt")).exists();
        assertThat(jar).doesNotExist();

        // Version déjà installée, déposée à nouveau.
        installed("2", "0.2.0", 2);
        Path again = Files.writeString(depot.resolve("encore.jar"), "logiciel 0.2.0");
        Files.writeString(depot.resolve("encore.jar" + ReleaseStore.MANIFEST_SUFFIX),
                manifest(again, "0.2.0", 2).toJson());
        messages.clear();
        store().importDepot();
        assertThat(messages).anyMatch(m -> m.contains("déjà installée"));
        try (var left = Files.list(dir.resolve("maj/versions"))) {
            assertThat(left.map(p -> p.getFileName().toString())).as("aucun dossier de préparation laissé")
                    .containsExactly("2");
        }

        new ReleaseStore(dir.resolve("vide"), null, null, messages::add).importDepot();
    }

    @Test
    void manifestsAreValidated() throws IOException {
        Path jar = Files.writeString(dir.resolve("box.jar"), "x");
        String sha = ReleaseVerifier.sha256(jar);
        ReleaseManifest.Artifact artifact = new ReleaseManifest.Artifact("box.jar", 1, sha);

        assertThatThrownBy(() -> new ReleaseManifest(Suite.ID, "p", "1.0 bis", 1, artifact, NOW))
                .hasMessageContaining("Version invalide");
        assertThatThrownBy(() -> new ReleaseManifest(Suite.ID, "p", null, 1, artifact, NOW))
                .hasMessageContaining("Version invalide");
        assertThatThrownBy(() -> new ReleaseManifest(Suite.ID, "p", "1", 0, artifact, NOW))
                .hasMessageContaining("commence à 1");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact("../box.jar", 1, sha)).hasMessageContaining("Nom");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact("a..b", 1, sha)).hasMessageContaining("Nom");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact(null, 1, sha)).hasMessageContaining("Nom");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact("box.jar", 0, sha)).hasMessageContaining("vide");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact("box.jar", 1, "abc")).hasMessageContaining("Empreinte");
        assertThatThrownBy(() -> new ReleaseManifest.Artifact("box.jar", 1, null)).hasMessageContaining("Empreinte");

        ReleaseVerifier verifier = new ReleaseVerifier(PUBLISHER.publicKey(), ReleaseManifest.BOX);
        SignedDocument otherSuite = SignedDocument.sign(manifest(jar, "1", 1).payload().replace("\"IU1\"", "\"IU2\""),
                PUBLISHER);
        assertThatThrownBy(() -> verifier.verifyManifest(otherSuite)).hasMessageContaining("IU2");
        SignedDocument unknown = SignedDocument.sign("{\"inconnu\":1}", PUBLISHER);
        assertThatThrownBy(() -> verifier.verifyManifest(unknown)).isInstanceOf(ReleaseException.class)
                .hasMessageContaining("illisible");
        assertThatThrownBy(() -> verifier.verifyManifest(SignedDocument.sign("null", PUBLISHER)))
                .hasMessageContaining("vide");

        Path keyFile = dir.resolve("cle.pub.json");
        PublisherKey.write(keyFile, "ImagUnity", PUBLISHER.publicKey());
        assertThat(PublisherKey.read(keyFile).key().fingerprint()).isEqualTo(PUBLISHER.publicKey().fingerprint());
        Files.writeString(keyFile, Files.readString(keyFile, StandardCharsets.UTF_8).replace("\"IU1\"", "\"IU2\""));
        assertThatThrownBy(() -> PublisherKey.read(keyFile)).hasMessageContaining("IU2");
        assertThat(new ReleaseException("x", new IOException()).getCause()).isInstanceOf(IOException.class);
    }

    @Test
    void anInstalledVersionAndTheStateAreForcedToDisk() throws IOException {
        Path maj = dir.resolve("maj");
        Path deposited = Files.writeString(Files.createDirectories(maj.resolve("depot")).resolve("box.jar"), "v2");
        Files.writeString(Path.of(deposited + ReleaseStore.MANIFEST_SUFFIX), manifest(deposited, "0.2.0", 2).toJson());
        List<String> forced = new ArrayList<>();
        ReleaseStore durable = new ReleaseStore(maj, new ReleaseVerifier(PUBLISHER.publicKey(), ReleaseManifest.BOX),
                Clock.fixed(NOW, ZoneOffset.UTC), messages::add, path -> {
                    assertThat(path).exists();
                    forced.add(maj.relativize(path).toString().replaceAll("installation-2-[0-9]+", "prepa"));
                });

        durable.importDepot();
        assertThat(forced).containsExactly("versions/.prepa/box.jar", "versions/.prepa/manifeste.json",
                "versions/.prepa", "versions", "");

        forced.clear();
        durable.choose(dir.resolve("absent.jar"));
        assertThat(forced).containsExactly("etat.json.nouveau", "", "etat.copie.json.nouveau", "");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anInstalledVersionIsReadableByTheAccountOfTheBox() throws IOException {
        Path deposited = Files.writeString(Files.createDirectories(dir.resolve("maj/depot")).resolve("box.jar"), "v2");
        Files.writeString(Path.of(deposited + ReleaseStore.MANIFEST_SUFFIX), manifest(deposited, "0.2.0", 2).toJson());

        store().importDepot();

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("maj/versions/2"))))
                .isEqualTo("rwxr-xr-x");
    }

    @Test
    void anIncidentInTheDepositNeverPreventsStarting() throws IOException {
        Path latest = installed("3", "0.3.0", 3);
        Path depot = Files.createDirectories(dir.resolve("maj/depot"));
        Files.writeString(depot.resolve("box.jar" + ReleaseStore.MANIFEST_SUFFIX), "pas du json");
        Files.writeString(depot.resolve("refusees"), "fichier à la place du dossier");

        store().importDepot();

        assertThat(messages).anyMatch(m -> m.contains("Version déposée refusée"))
                .anyMatch(m -> m.contains("non rangée dans refusees"));
        assertThat(store().choose(dir.resolve("absent.jar")).jar()).isEqualTo(latest);
    }

    /** Serveur qui publie {@code latest.json}, puis envoie l'artefact comme {@code sender} le décide. */
    private void fetchFrom(HttpHandler sender, TimedInputStream.Limits limits) throws IOException {
        Path jar = Files.writeString(dir.resolve("box.jar"), "x".repeat(1000));
        byte[] latest = manifest(jar, "0.2.0", 2).toJson().getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/latest.json", exchange -> {
            exchange.sendResponseHeaders(200, latest.length);
            exchange.getResponseBody().write(latest);
            exchange.close();
        });
        server.createContext("/box.jar", sender);
        server.start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            store().fetch(new UpdateServer(base, http, limits), 0, 0, "box");
        } finally {
            executor.shutdownNow();
            server.stop(0);
        }
    }

    private static void pause(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aServerThatGoesSilentIsAbandoned() throws IOException {
        fetchFrom(exchange -> {
            exchange.sendResponseHeaders(200, 1000);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            pause(60_000);
        }, new TimedInputStream.Limits(Duration.ofMillis(300), Duration.ofMinutes(1)));

        assertThat(messages).anyMatch(m -> m.contains("Serveur muet ou trop lent"));
        assertThat(dir.resolve("maj/telechargement/box.jar")).doesNotExist();
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aServerThatSendsDropByDropIsAbandoned() throws IOException {
        fetchFrom(exchange -> {
            exchange.sendResponseHeaders(200, 1000);
            for (int i = 0; i < 1000; i++) {
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
                pause(50);
            }
        }, new TimedInputStream.Limits(Duration.ofSeconds(5), Duration.ofMillis(600)));

        assertThat(messages).anyMatch(m -> m.contains("Serveur muet ou trop lent"));
    }

    @Test
    void aVersionStillBeingCopiedIsLeftInTheDeposit() throws IOException {
        Path depot = Files.createDirectories(dir.resolve("maj/depot"));
        Path jar = Files.writeString(depot.resolve("box.jar"), "logiciel 0.2.0");
        Path manifestFile = Path.of(jar + ReleaseStore.MANIFEST_SUFFIX);
        Files.writeString(manifestFile, manifest(jar, "0.2.0", 2).toJson());

        Files.delete(jar);
        store().importDepot();
        assertThat(messages).as("manifeste copié avant l'artefact").singleElement().asString().contains("incomplète");
        messages.clear();
        Files.writeString(jar, "logic");
        store().importDepot();
        assertThat(messages).as("artefact en cours de copie").singleElement().asString().contains("incomplète");
        assertThat(manifestFile).exists();
        assertThat(jar).exists();

        Files.writeString(jar, "logiciel 0.2.0");
        store().importDepot();
        assertThat(store().highestInstalled()).as("copie terminée").isEqualTo(2);
    }

    @Test
    void leftoversOfInterruptedInstallationsAreRemoved() throws IOException {
        Path versions = dir.resolve("maj/versions");
        Path old = Files.createDirectories(versions.resolve(".installation-5-123"));
        Files.writeString(old.resolve("box.jar"), "reste");
        Path current = Files.createDirectories(versions.resolve(".installation-6-456"));
        Path oldDownload = Files.writeString(Files.createDirectories(dir.resolve("maj/telechargement"))
                .resolve("vieux.jar"), "reste");
        Path currentDownload = Files.writeString(dir.resolve("maj/telechargement/box.jar"), "en cours");
        Path kept = installed("3", "0.3.0", 3);
        FileTime yesterday = FileTime.from(NOW.minus(Duration.ofHours(25)));
        for (Path path : List.of(old, oldDownload, kept.getParent())) {
            Files.setLastModifiedTime(path, yesterday);
        }

        store().removeLeftovers();

        assertThat(old).doesNotExist();
        assertThat(oldDownload).doesNotExist();
        assertThat(current).as("installation peut-être en cours").exists();
        assertThat(currentDownload).exists();
        assertThat(kept).exists();
        new ReleaseStore(dir.resolve("vide"), null, null, messages::add).removeLeftovers();
        assertThat(messages).hasSize(2).allMatch(m -> m.startsWith("Reste d'une installation interrompue supprimé"));
    }

    /** Fichier dont la dernière modification remonte à ce délai. */
    private static void age(Path file, Duration age) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(NOW.minus(age)));
    }

    @Test
    void aCopyInProgressIsNotRefusedEvenAtItsFinalSize() throws IOException {
        Path depot = Files.createDirectories(dir.resolve("maj/depot"));
        Path jar = Files.writeString(depot.resolve("box.jar"), "logiciel 0.2.0");
        Path manifestFile = Path.of(jar + ReleaseStore.MANIFEST_SUFFIX);
        String complete = manifest(jar, "0.2.0", 2).toJson();

        Files.writeString(manifestFile, complete.substring(0, 100)); // manifeste à moitié copié
        age(manifestFile, Duration.ofMinutes(1));
        store().importDepot();
        assertThat(messages).singleElement().asString().contains("laissée dans le dépôt").contains("illisible");

        messages.clear();
        Files.writeString(manifestFile, complete);
        age(manifestFile, Duration.ofDays(1)); // date de l'original gardée par la copie
        Files.write(jar, new byte["logiciel 0.2.0".length()]); // place réservée, contenu à venir
        age(jar, Duration.ofMinutes(1));
        store().importDepot();
        assertThat(messages).singleElement().asString().contains("laissée dans le dépôt").contains("contenu");
        assertThat(depot.resolve("refusees")).doesNotExist();
        assertThat(store().highestInstalled()).isZero();

        Files.writeString(jar, "logiciel 0.2.0");
        age(jar, Duration.ZERO);
        store().importDepot();
        assertThat(store().highestInstalled()).as("copie finie : installée sans délai").isEqualTo(2);
    }

    @Test
    void aBadVersionIsRefusedOnceItNoLongerChanges() throws IOException {
        Path depot = Files.createDirectories(dir.resolve("maj/depot"));
        Path jar = Files.writeString(depot.resolve("box.jar"), "logiciel 0.2.0");
        Path manifestFile = Path.of(jar + ReleaseStore.MANIFEST_SUFFIX);
        Files.writeString(manifestFile, manifest(jar, "0.2.0", 2).toJson());
        Files.writeString(jar, "logiciel 9.9.9"); // même taille
        Path unreadable = Files.writeString(depot.resolve("autre.jar" + ReleaseStore.MANIFEST_SUFFIX), "{");
        for (Path file : List.of(jar, manifestFile, unreadable)) {
            age(file, ManualDeposit.STILL);
        }

        store().importDepot();

        assertThat(messages).hasSize(2).allMatch(m -> m.contains("refusée"));
        assertThat(depot.resolve("refusees/box.jar")).exists();
        assertThat(depot.resolve("refusees/autre.jar" + ReleaseStore.MANIFEST_SUFFIX)).exists();
        assertThat(store().highestInstalled()).isZero();
    }

    @Test
    void anUnreadableStateIsRepairedFromItsCopy() throws IOException {
        installed("3", "0.3.0", 3);
        store().choose(dir.resolve("absent.jar"));
        Path state = dir.resolve("maj/etat.json");
        Path copy = dir.resolve("maj/etat.copie.json");
        String expected = Files.readString(state);
        assertThat(copy).hasContent(expected);

        for (Path damaged : List.of(state, copy)) {
            for (String content : new String[] {"", "{\"sequence\":", "{}"}) {
                Files.writeString(damaged, content);
                messages.clear();
                assertThat(store().installed()).get().extracting(ReleaseStore.Installed::sequence).isEqualTo(3L);
                store().choose(dir.resolve("absent.jar"));
                assertThat(messages).anyMatch(m -> m.contains("rétabli")
                        && m.contains(damaged.getFileName().toString()));
                assertThat(damaged).hasContent(expected);
            }
        }

        Files.delete(copy); // box installée avant la seconde copie
        messages.clear();
        store().choose(dir.resolve("absent.jar"));
        assertThat(copy).hasContent(expected);
        assertThat(messages).noneMatch(m -> m.contains("rétabli"));
    }

    @Test
    void theHighestCopyOfTheStateForbidsRollbacks() throws IOException {
        installed("5", "0.5.0", 5);
        store().choose(dir.resolve("absent.jar"));
        installed("3", "0.3.0", 3);
        InstalledVersions.delete(dir.resolve("maj/versions/5"));
        Files.writeString(dir.resolve("maj/etat.json"),
                "{\"sequence\":3,\"version\":\"0.3.0\",\"at\":\"" + NOW + "\"}");

        assertThatThrownBy(() -> store().choose(dir.resolve("absent.jar"))).isInstanceOf(ReleaseException.class)
                .hasMessageContaining("Retour en arrière refusé").hasMessageContaining("n° 5");
    }

    @Test
    void anUnreadableStateWithoutACopyIsRefusedWithInstructions() throws IOException {
        installed("3", "0.3.0", 3);
        Files.writeString(dir.resolve("maj/etat.json"), "");
        Files.writeString(dir.resolve("maj/etat.copie.json"), "{");

        assertThatThrownBy(() -> store().choose(dir.resolve("absent.jar"))).isInstanceOf(ReleaseException.class)
                .hasMessageContaining("illisible").hasMessageContaining("supprimer etat.json et etat.copie.json");
        assertThat(dir.resolve("maj/versions/3")).as("rien n'est supprimé").exists();
    }
}
