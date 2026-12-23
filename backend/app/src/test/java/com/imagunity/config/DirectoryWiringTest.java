package com.imagunity.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.EntryCache;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.PeerAuthorization;
import com.imagunity.orchestration.PeerHandshake;
import com.imagunity.transport.DisabledTransport;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Annuaire activé dans l'application, face à un faux service d'annuaire. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DirectoryWiringTest {

    private static final HybridKeyPair ORG_KEYS = HybridKeyPair.generate();
    private static final Organization ORGANIZATION = new Organization("chu-exemple", ORG_KEYS);
    private static final UUID PARTNER = UUID.randomUUID();
    private static HttpServer directoryService;
    private static Path dir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        try {
            dir = Files.createTempDirectory("box-annuaire");
            Path key = dir.resolve("organisation.pub.json");
            KeyFiles.writeOrganizationPublic(key, "chu-exemple", ORG_KEYS.publicKey());
            SignedDocument partner = ORGANIZATION.enroll(EnrollmentRequest.create(HybridKeyPair.generate(), PARTNER,
                    "CHU Exemple — site B", Map.of(), Instant.now()), Instant.now(), Duration.ofDays(30), 1);
            directoryService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            directoryService.createContext("/directory/v1/entries", exchange -> {
                byte[] body = ("{\"organization\":\"chu-exemple\",\"entries\":[" + partner.toJson() + "]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            directoryService.start();
            registry.add("imagunity.directory.url", () -> "http://127.0.0.1:" + directoryService.getAddress().getPort());
            registry.add("imagunity.directory.organization-key", key::toString);
            // Empreinte recopiée « à la main » : minuscules et espaces acceptés.
            registry.add("imagunity.directory.organization-code",
                    () -> ORG_KEYS.publicKey().shortCode().toLowerCase().replace("-", " "));
            registry.add("imagunity.directory.identity-file", () -> dir.resolve("identite.json").toString());
            registry.add("imagunity.orchestration.outbox-dir", () -> dir.resolve("outbox").toString());
            registry.add("spring.datasource.url", () -> "jdbc:h2:mem:annuaire-" + UUID.randomUUID()
                    + ";DB_CLOSE_DELAY=-1");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stop() {
        directoryService.stop(0);
    }

    @Autowired
    private Environment environment;
    @Autowired
    private LocalDirectory directory;
    @Autowired
    private BoxIdentity identity;
    @Autowired
    private PeerAuthorization authorization;
    @Autowired
    private com.imagunity.orchestration.SendOrchestrator sendOrchestrator;
    @Autowired
    private TransferRepository transfers;
    @Autowired
    private PeerRepository peers;

    private HttpResponse<String> get(String path) throws Exception {
        String credentials = Base64.getEncoder().encodeToString("operateur:mot-de-passe-de-test".getBytes());
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + environment.getProperty("local.server.port") + path))
                .header("Authorization", "Basic " + credentials).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void synchronizesAndShowsTheDirectory() throws Exception {
        for (int i = 0; i < 100 && directory.entry(PARTNER).isEmpty(); i++) {
            Thread.sleep(50);
        }

        HttpResponse<String> view = get("/api/v1/directory");
        HttpResponse<String> request = get("/api/v1/directory/enrollment-request?name=Site%20A");

        assertThat(directory.entry(PARTNER)).isPresent();
        assertThat(view.statusCode()).isEqualTo(200);
        assertThat(view.body()).contains("\"enabled\":true").contains(identity.boxId().toString())
                .contains("CHU Exemple — site B").contains("ACTIVE");
        assertThat(EnrollmentRequest.verify(SignedDocument.fromJson(request.body())).boxId())
                .isEqualTo(identity.boxId());
        assertThat(Files.readString(dir.resolve("identite.json.id")).strip()).isEqualTo(identity.boxId().toString());
    }

    @Test
    void unverifiedPartnerIsRefused() throws Exception {
        peers.save(new Peer("box-b", 5, "box-b", Instant.now()));
        Path file = Files.write(Files.createDirectories(dir.resolve("in/2.25.8/2.25.8.1")).resolve("i.dcm"),
                new byte[300]);

        sendOrchestrator.submit(new ReceivedStudy("2.25.8", "IU_TO_B", "box-b", Set.of("ORTHANC_A"),
                List.of(new ReceivedInstance("1.2", "2.25.8.1.1", "2.25.8.1", "1.2", file, 300)), Instant.now(),
                Instant.now()));
        Optional<Transfer> failed = Optional.empty();
        for (int i = 0; i < 400 && failed.isEmpty(); i++) {
            Thread.sleep(50);
            failed = transfers.findByStates(Set.of(TransferState.FAILED)).stream()
                    .filter(t -> t.studyInstanceUid().equals("2.25.8")).findFirst();
        }

        assertThat(authorization.refusal(peers.findByName("box-b").orElseThrow())).isPresent();
        assertThat(failed).hasValueSatisfying(t -> assertThat(t.errorMessage()).contains("pas encore vérifié"));
    }

    @Test
    void startupChecks() throws IOException {
        DirectoryConfiguration configuration = new DirectoryConfiguration();
        Path key = dir.resolve("organisation.pub.json");

        assertThatThrownBy(() -> configuration.organizationKey(new DirectoryProperties(null, key, "x", key,
                Duration.ofMinutes(5)))).hasMessageContaining("IMAGUNITY_DIRECTORY_URL");
        assertThatThrownBy(() -> configuration.organizationKey(new DirectoryProperties(URI.create("http://x"),
                null, "x", key, Duration.ofMinutes(5)))).hasMessageContaining("IMAGUNITY_DIRECTORY_ORGANIZATION_KEY");
        assertThatThrownBy(() -> configuration.organizationKey(new DirectoryProperties(URI.create("http://x"),
                key, "AAAA-BBBB", key, Duration.ofMinutes(5))))
                .hasMessageContaining(ORG_KEYS.publicKey().shortCode());

        Path keys = dir.resolve("autre/identite.json");
        BoxIdentity created = DirectoryConfiguration.loadOrCreateIdentity(keys);
        BoxIdentity reloaded = DirectoryConfiguration.loadOrCreateIdentity(keys);
        assertThat(reloaded.boxId()).isEqualTo(created.boxId());
        assertThat(reloaded.keys().publicKey().fingerprint()).isEqualTo(created.keys().publicKey().fingerprint());

        // Identité en clair, puis phrase de passe fournie : chiffrée sur place, même identité.
        char[] phrase = "phrase de la box de test".toCharArray();
        BoxIdentity migrated = DirectoryConfiguration.loadOrCreateIdentity(keys, phrase);
        assertThat(migrated.boxId()).isEqualTo(created.boxId());
        assertThat(KeyFiles.isProtected(keys)).isTrue();
        assertThat(DirectoryConfiguration.loadOrCreateIdentity(keys, phrase).boxId()).isEqualTo(created.boxId());
        assertThatThrownBy(() -> DirectoryConfiguration.loadOrCreateIdentity(keys, null))
                .hasMessageContaining("IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE");

        Path fresh = dir.resolve("neuve/identite.json");
        DirectoryConfiguration.loadOrCreateIdentity(fresh, phrase);
        assertThat(KeyFiles.isProtected(fresh)).isTrue();

        Path phraseFile = Files.writeString(dir.resolve("phrase.txt"), "phrase de la box de test\n");
        assertThat(new DirectoryProperties(null, null, null, keys, Duration.ofMinutes(5), "ignorée",
                phraseFile.toString()).passphrase()).isEqualTo(phrase);
        assertThat(new DirectoryProperties(null, null, null, keys, Duration.ofMinutes(5), "directe", "")
                .passphrase()).isEqualTo("directe".toCharArray());
        assertThat(new DirectoryProperties(null, null, null, keys, Duration.ofMinutes(5), "", null)
                .passphrase()).isNull();
        Path emptyFile = Files.writeString(dir.resolve("vide.txt"), "\n");
        DirectoryProperties empty = new DirectoryProperties(null, null, null, keys, Duration.ofMinutes(5), null,
                emptyFile.toString());
        assertThatThrownBy(empty::passphrase).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("vide.txt");
        // Clés protégées par le TPM : la phrase ne sert plus, son fichier peut avoir été vidé.
        assertThat(new DirectoryProperties(null, null, null, keys, Duration.ofMinutes(5), null,
                emptyFile.toString(), true, null, null).passphrase()).isNull();
    }

    @Test
    void anIdentityCreationInterruptedByAStopIsResumed() throws IOException {
        // Arrêt après l'écriture de l'identifiant, puis des clés de chiffrement : la création reprend, même identifiant.
        Path keys = dir.resolve("interrompue/identite.json");
        Files.createDirectories(keys.getParent());
        UUID id = UUID.randomUUID();
        Files.writeString(Path.of(keys + ".id"), id.toString());
        Path encryption = DirectoryConfiguration.encryptionFileOf(keys);
        Files.writeString(encryption, "clés précédentes");

        BoxIdentity resumed = DirectoryConfiguration.loadOrCreateIdentity(keys);

        assertThat(resumed.boxId()).isEqualTo(id);
        assertThat(DirectoryConfiguration.loadOrCreateIdentity(keys).encryption().publicKey().fingerprint())
                .isEqualTo(resumed.encryption().publicKey().fingerprint());

        // Clé de signature perdue : les clés de chiffrement qui l'accompagnaient sont mises de côté, jamais effacées.
        assertThat(Path.of(encryption + ".ancien")).hasContent("clés précédentes");
        String lost = Files.readString(encryption);
        Files.delete(keys);
        assertThat(DirectoryConfiguration.loadOrCreateIdentity(keys).boxId()).isEqualTo(id);
        assertThat(Path.of(encryption + ".ancien")).hasContent("clés précédentes");
        assertThat(Path.of(encryption + ".ancien-2")).hasContent(lost);

        // Clés sans identifiant (fichier perdu) : refus explicite, rien n'est recréé.
        Files.delete(Path.of(keys + ".id"));
        assertThatThrownBy(() -> DirectoryConfiguration.loadOrCreateIdentity(keys))
                .hasMessageContaining("Identifiant de la box absent");
    }

    @Test
    void encryptionKeysAreCreatedProtectedAndMigrated() throws IOException {
        char[] phrase = "phrase de la box de test".toCharArray();
        Path fresh = dir.resolve("chiffree/identite.json");
        BoxIdentity created = DirectoryConfiguration.loadOrCreateIdentity(fresh, phrase);
        Path encryption = DirectoryConfiguration.encryptionFileOf(fresh);
        assertThat(KeyFiles.isProtected(encryption)).isTrue();
        assertThat(DirectoryConfiguration.loadOrCreateIdentity(fresh, phrase).encryption().publicKey().fingerprint())
                .isEqualTo(created.encryption().publicKey().fingerprint());

        // Identité antérieure au chiffrement applicatif : ses clés de chiffrement sont créées au démarrage.
        Path older = dir.resolve("ancienne/identite.json");
        BoxIdentity before = DirectoryConfiguration.loadOrCreateIdentity(older);
        Files.delete(DirectoryConfiguration.encryptionFileOf(older));
        BoxIdentity after = DirectoryConfiguration.loadOrCreateIdentity(older);
        assertThat(after.boxId()).isEqualTo(before.boxId());
        assertThat(Files.exists(DirectoryConfiguration.encryptionFileOf(older))).isTrue();
        assertThat(KeyFiles.isProtected(DirectoryConfiguration.encryptionFileOf(older))).isFalse();

        // Phrase de passe fournie ensuite : les deux fichiers sont chiffrés sur place.
        BoxIdentity migrated = DirectoryConfiguration.loadOrCreateIdentity(older, phrase);
        assertThat(KeyFiles.isProtected(DirectoryConfiguration.encryptionFileOf(older))).isTrue();
        assertThat(migrated.encryption().publicKey().fingerprint())
                .isEqualTo(after.encryption().publicKey().fingerprint());

        DirectoryConfiguration configuration = new DirectoryConfiguration();
        assertThat(configuration.packetEncryption(null, created, new MockEnvironment())).isNotNull();
        assertThat(configuration.packetEncryption(null, created, new MockEnvironment()
                .withProperty(DirectoryConfiguration.ENCRYPTION_REQUIRED, "true"))).isNotNull();
        // Ancien mode « paquets en clair » : la box refuse de démarrer.
        assertThatThrownBy(() -> configuration.packetEncryption(null, created, new MockEnvironment()
                .withProperty(DirectoryConfiguration.ENCRYPTION_REQUIRED, "false")))
                .hasMessageContaining("IMAGUNITY_DIRECTORY_ENCRYPTION_REQUIRED").hasMessageContaining("obligatoire");
    }

    @Test
    void aBoxStillSetToDoWithoutTheDirectoryOrTheCentralConfigurationRefusesToStart() {
        DirectoryConfiguration.refuseRemovedSwitches(new MockEnvironment());
        DirectoryConfiguration.refuseRemovedSwitches(new MockEnvironment()
                .withProperty("imagunity.directory.enabled", "true")
                .withProperty("imagunity.central-configuration.enabled", "true"));

        assertThatThrownBy(() -> DirectoryConfiguration.refuseRemovedSwitches(new MockEnvironment()
                .withProperty("imagunity.directory.enabled", "false")))
                .hasMessageContaining("IMAGUNITY_DIRECTORY_ENABLED=false").hasMessageContaining("obligatoires");
        assertThatThrownBy(() -> DirectoryConfiguration.refuseRemovedSwitches(new MockEnvironment()
                .withProperty("imagunity.central-configuration.enabled", " false ")))
                .hasMessageContaining("IMAGUNITY_CENTRAL_CONFIGURATION");
        // Nom exact de l'ancienne variable d'environnement.
        assertThatThrownBy(() -> DirectoryConfiguration.refuseRemovedSwitches(new MockEnvironment()
                .withProperty("IMAGUNITY_CENTRAL_CONFIGURATION", "false")))
                .hasMessageContaining("IMAGUNITY_CENTRAL_CONFIGURATION=false");
    }

    @Test
    void unreachableDirectoryStillGreetsPartners() {
        EntryCache none = new EntryCache() {
            @Override
            public void save(UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
            }

            @Override
            public List<SignedDocument> entries() {
                return List.of();
            }
        };
        LocalDirectory local = new LocalDirectory(new EntryVerifier("chu-exemple", ORG_KEYS.publicKey(),
                SerialMemory.inMemory(), Clock.systemUTC()), none, Clock.systemUTC());
        List<Runnable> greeted = new java.util.ArrayList<>();
        PeerHandshake handshake = new PeerHandshake(new InMemoryPeers(), new DisabledTransport(), identity, local,
                Runnable::run, Clock.systemUTC(),
                Duration.ofHours(1));

        DirectoryConfiguration.synchronize(local, new DirectoryClient(URI.create("http://127.0.0.1:1"),
                Duration.ofSeconds(1)), handshake, greeted::add);

        assertThat(local.lastSync().error()).contains("injoignable");
        assertThat(greeted).hasSize(1);
        greeted.getFirst().run();
    }

    @Test
    void synchronizationAlsoReadsRecognitionsAndPartnerEntries() throws Exception {
        com.imagunity.directory.Organization org = new com.imagunity.directory.Organization("chu-exemple", ORG_KEYS);
        com.imagunity.directory.Organization partner = new com.imagunity.directory.Organization("bourgogne-fc",
                HybridKeyPair.generate());
        String relay = "https://relais.bourgogne-fc.example";
        com.imagunity.directory.Recognition.Partner p = new com.imagunity.directory.Recognition.Partner(partner.id(),
                partner.publicKey().encoded(), "https://annuaire.bourgogne-fc.example", List.of(relay));
        Instant now = Instant.now();
        SignedDocument recognition = org.recognize(p, new com.imagunity.directory.Recognition.Scope(List.of("*"),
                List.of("*")), now, Duration.ofDays(90));
        UUID foreign = UUID.randomUUID();
        SignedDocument entry = partner.enroll(com.imagunity.directory.EnrollmentRequest.create(HybridKeyPair.generate(),
                foreign, "Box de Bourgogne", java.util.Map.of("iu", relay + "/iu/v1/queues/q"), now), now,
                Duration.ofDays(30), 1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/directory/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = path.endsWith("/recognitions") ? "{\"organization\":\"chu-exemple\",\"recognitions\":["
                    + recognition.toJson() + "]}" : path.contains("/partners/")
                    ? "{\"organization\":\"bourgogne-fc\",\"entries\":[" + entry.toJson() + "]}"
                    : "{\"organization\":\"chu-exemple\",\"entries\":[]}";
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        EntryCache none = new EntryCache() {
            @Override
            public void save(UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
            }

            @Override
            public List<SignedDocument> entries() {
                return List.of();
            }
        };
        try {
            LocalDirectory local = new LocalDirectory(new EntryVerifier("chu-exemple", ORG_KEYS.publicKey(),
                    SerialMemory.inMemory(), Clock.systemUTC()), none, Clock.systemUTC())
                    .federate(new com.imagunity.directory.RecognitionVerifier("chu-exemple", ORG_KEYS.publicKey(),
                            SerialMemory.inMemory()), SerialMemory.inMemory());
            PeerHandshake handshake = new PeerHandshake(new InMemoryPeers(), new DisabledTransport(), identity, local,
                    Runnable::run, Clock.systemUTC(),
                Duration.ofHours(1));
            DirectoryConfiguration.synchronize(local, new DirectoryClient(URI.create("http://127.0.0.1:"
                    + server.getAddress().getPort()), Duration.ofSeconds(5)), handshake, r -> { });
            assertThat(local.recognitions()).hasSize(1);
            assertThat(local.entry(foreign)).isPresent();
            assertThat(local.partnerOf(foreign)).isPresent();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anEntryReadWhileTheDatabaseIsDownIsReadAgain() throws Exception {
        UUID box = UUID.randomUUID();
        SignedDocument entry = new com.imagunity.directory.Organization("chu-exemple", ORG_KEYS).enroll(
                com.imagunity.directory.EnrollmentRequest.create(HybridKeyPair.generate(), box, "Box",
                        java.util.Map.of(), Instant.now()), Instant.now(), Duration.ofDays(30), 1);
        // Lecture par différence : l'entrée n'est servie que par une lecture complète (since=0).
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/directory/v1/entries", exchange -> {
            boolean full = "since=0".equals(exchange.getRequestURI().getQuery());
            byte[] bytes = ("{\"organization\":\"chu-exemple\",\"cursor\":7,\"entries\":[" + (full ? entry.toJson()
                    : "") + "]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        boolean[] down = {true};
        EntryCache cache = new EntryCache() {
            @Override
            public void save(UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
                if (down[0]) {
                    throw new IllegalStateException("base indisponible");
                }
            }

            @Override
            public List<SignedDocument> entries() {
                return List.of();
            }
        };
        try {
            LocalDirectory local = new LocalDirectory(new EntryVerifier("chu-exemple", ORG_KEYS.publicKey(),
                    SerialMemory.inMemory(), Clock.systemUTC()), cache, Clock.systemUTC());
            DirectoryClient client = new DirectoryClient(URI.create("http://127.0.0.1:"
                    + server.getAddress().getPort()), Duration.ofSeconds(5));
            assertThatThrownBy(() -> DirectoryConfiguration.synchronize(local, client, null, Runnable::run))
                    .hasMessageContaining("base indisponible");
            down[0] = false;
            PeerHandshake handshake = new PeerHandshake(new InMemoryPeers(), new DisabledTransport(), identity, local,
                    Runnable::run, Clock.systemUTC(), Duration.ofHours(1));
            DirectoryConfiguration.synchronize(local, client, handshake, r -> { });
            assertThat(local.entry(box)).as("relue dès l'intervalle suivant").isPresent();
        } finally {
            server.stop(0);
        }
    }

    /** Dépôt de partenaires vide. */
    private static final class InMemoryPeers implements PeerRepository {
        @Override
        public void save(Peer peer) {
        }

        @Override
        public Optional<Peer> findByName(String name) {
            return Optional.empty();
        }

        @Override
        public Optional<Peer> findByTransportPeerId(long transportPeerId) {
            return Optional.empty();
        }

        @Override
        public List<Peer> findAll() {
            return List.of();
        }

        @Override
        public void delete(String name) {
        }
    }
}
