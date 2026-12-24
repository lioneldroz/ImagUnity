package com.imagunity.directoryserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.ConflictException;
import com.imagunity.directoryserver.configuration.ConfigurationService;
import com.imagunity.directoryserver.configuration.ConfigurationStore;
import com.imagunity.directoryserver.entries.EntryStore;
import com.imagunity.directoryserver.entries.PublicationService;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Service d'annuaire par HTTP réel, sur H2 en mode PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DirectoryServerTest {

    private static final HybridKeyPair ORG_KEYS = HybridKeyPair.generate();
    private static final Organization ORGANIZATION = new Organization("chu-exemple", ORG_KEYS);
    private static final Instant NOW = Instant.now();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        try {
            Path key = Files.createTempDirectory("annuaire").resolve("organisation.pub.json");
            OrganizationPublicKey.write(key, "chu-exemple", ORG_KEYS.publicKey());
            registry.add("imagunity.directory.organization-key", key::toString);
            registry.add("imagunity.directory.organization-code", () -> ORG_KEYS.publicKey().shortCode());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Autowired
    private Environment environment;

    @Autowired
    private javax.sql.DataSource dataSource;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> publish(String body, String account) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/directory/v1/entries"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (account != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString(account.getBytes(StandardCharsets.UTF_8)));
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + environment.getProperty("local.server.port") + path);
    }

    private static SignedDocument enrolled(UUID box, String name, long serial) {
        SignedDocument request = EnrollmentRequest.create(HybridKeyPair.generate(), box, name,
                Map.of("simplex", "simplex:/contact#" + box), NOW);
        return ORGANIZATION.enroll(request, NOW, Duration.ofDays(30), serial);
    }

    @Test
    void publishesReadsAndRevokesEntries() throws Exception {
        UUID box = UUID.randomUUID();
        SignedDocument entry = enrolled(box, "CHU Exemple — site B", 1);

        assertThat(publish(entry.toJson(), "responsable:secret-de-test").statusCode()).isEqualTo(201);
        assertThat(publish(entry.toJson(), "responsable:secret-de-test").statusCode()).as("idempotent").isEqualTo(200);

        HttpResponse<String> current = get("/directory/v1/entries/" + box);
        assertThat(current.statusCode()).isEqualTo(200);
        assertThat(SignedDocument.fromJson(current.body())).isEqualTo(entry);
        assertThat(get("/directory/v1/entries").body()).contains("\"organization\":\"chu-exemple\"")
                .contains(box.toString().substring(0, 0) + "payload");

        SignedDocument revoked = ORGANIZATION.revoke(entry, NOW.plusSeconds(60), "Box volée");
        assertThat(publish(revoked.toJson(), "responsable:secret-de-test").statusCode()).isEqualTo(201);
        assertThat(SignedDocument.fromJson(get("/directory/v1/entries/" + box).body())).isEqualTo(revoked);
        assertThat(get("/directory/v1/entries/" + box + "/history").body()).contains("\\\"serial\\\":1")
                .contains("\\\"serial\\\":2");

        HttpResponse<String> rollback = publish(entry.toJson(), "responsable:secret-de-test");
        assertThat(rollback.statusCode()).isEqualTo(409);
        assertThat(rollback.body()).contains("Retour en arrière");
        HttpResponse<String> otherSameSerial = publish(enrolled(box, "Autre", 2).toJson(), "responsable:secret-de-test");
        assertThat(otherSameSerial.statusCode()).isEqualTo(409);
        assertThat(otherSameSerial.body()).contains("Une autre entrée n° 2");
    }

    @Test
    void invalidEntriesAreRefused() throws Exception {
        SignedDocument foreign = new Organization("chu-exemple", HybridKeyPair.generate()).enroll(
                EnrollmentRequest.create(HybridKeyPair.generate(), UUID.randomUUID(), "Intrus", Map.of(), NOW), NOW,
                Duration.ofDays(30), 1);

        HttpResponse<String> forged = publish(foreign.toJson(), "responsable:secret-de-test");
        HttpResponse<String> garbage = publish("pas du json", "responsable:secret-de-test");

        assertThat(forged.statusCode()).isEqualTo(422);
        assertThat(forged.body()).contains("non signée par le responsable");
        assertThat(garbage.statusCode()).isEqualTo(422);
        assertThat(garbage.body()).contains("illisible");

        HttpResponse<String> longName = publish(enrolled(UUID.randomUUID(), "x".repeat(257), 1).toJson(),
                "responsable:secret-de-test");
        assertThat(longName.statusCode()).isEqualTo(422);
        assertThat(longName.body()).contains("trop long");
    }

    @Test
    void twoSimultaneousPublicationsOfTheSameSerialGiveAConflict() {
        UUID box = UUID.randomUUID();
        EntryStore store = new EntryStore(dataSource);
        // Seconde publication du même numéro, dont la lecture du plus haut numéro a précédé l'écriture de la première.
        EntryStore late = new EntryStore(dataSource) {
            @Override
            public java.util.OptionalLong highestSerial(UUID boxId) {
                return java.util.OptionalLong.empty();
            }
        };
        PublicationService first = new PublicationService(store, "chu-exemple", ORG_KEYS.publicKey(),
                java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));
        PublicationService second = new PublicationService(late, "chu-exemple", ORG_KEYS.publicKey(),
                java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));
        first.publish(enrolled(box, "Site", 1));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> second.publish(enrolled(box, "Site bis", 1)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("vient d'être publiée");
    }

    @Test
    void twoSimultaneousPublicationsOfTheSameConfigurationNumberGiveAConflict() {
        long sequence = 1_000_000 + new java.util.Random().nextInt(1_000_000);
        ConfigurationStore store = new ConfigurationStore(dataSource);
        // Seconde publication du même numéro, dont la lecture du plus haut numéro a précédé l'écriture de la première.
        ConfigurationStore late = new ConfigurationStore(dataSource) {
            @Override
            public java.util.OptionalLong highestSequence() {
                return java.util.OptionalLong.empty();
            }
        };
        java.time.Clock clock = java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC);
        PublishedBoxes boxes = new PublishedBoxes(new EntryStore(dataSource), "chu-exemple", ORG_KEYS.publicKey(), clock);
        ConfigurationService first = new ConfigurationService(store, boxes, "chu-exemple", ORG_KEYS.publicKey(), clock);
        ConfigurationService second = new ConfigurationService(late, boxes, "chu-exemple", ORG_KEYS.publicKey(), clock);
        first.publish(configuration(sequence, "CT"));

        assertThatThrownBy(() -> second.publish(configuration(sequence, "MR")))
                .isInstanceOf(ConflictException.class).hasMessageContaining("vient d'être publiée");
    }

    private static SignedDocument configuration(long sequence, String modality) {
        return ORGANIZATION.signConfiguration(com.imagunity.directory.CentralConfiguration.draft("chu-exemple",
                com.imagunity.directory.CentralConfiguration.Target.everyone(), sequence, NOW, "responsable", "essai",
                new com.imagunity.directory.CentralConfiguration.Priority(5, java.util.List.of(
                        new com.imagunity.directory.CentralConfiguration.Rule("r", 1, Map.of("Modality", modality),
                                null, null))), null));
    }

    @Test
    void entryNumbersBecomeVisibleInTheOrderTheyAreDrawn() throws Exception {
        var transactions = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        EntryStore store = new EntryStore(dataSource);
        var verifier = new com.imagunity.directory.EntryVerifier("chu-exemple", ORG_KEYS.publicKey(),
                com.imagunity.directory.SerialMemory.inMemory(), java.time.Clock.systemUTC());
        SignedDocument slow = enrolled(UUID.randomUUID(), "Lente", 1);
        SignedDocument fast = enrolled(UUID.randomUUID(), "Rapide", 1);
        var drawn = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);

        // Première publication : numéro tiré, transaction pas encore validée.
        var first = java.util.concurrent.CompletableFuture.runAsync(() -> transactions.executeWithoutResult(s -> {
            store.save(verifier.verify(slow).entry(), slow, NOW);
            drawn.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(drawn.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var second = java.util.concurrent.CompletableFuture.runAsync(() -> transactions.executeWithoutResult(s ->
                store.save(verifier.verify(fast).entry(), fast, NOW)));
        Thread.sleep(300);
        assertThat(second).as("la seconde attend la fin de la première").isNotDone();
        release.countDown();
        first.get(5, java.util.concurrent.TimeUnit.SECONDS);
        second.get(5, java.util.concurrent.TimeUnit.SECONDS);

        var jdbc = org.springframework.jdbc.core.simple.JdbcClient.create(dataSource);
        long slowSeq = jdbc.sql("SELECT seq FROM box_entry WHERE display_name = 'Lente'").query(Long.class).single();
        long fastSeq = jdbc.sql("SELECT seq FROM box_entry WHERE display_name = 'Rapide'").query(Long.class).single();
        assertThat(slowSeq).as("numéros dans l'ordre des validations").isLessThan(fastSeq);
    }

    @Test
    void onlyThePublisherCanPublish() throws Exception {
        String entry = enrolled(UUID.randomUUID(), "B", 1).toJson();

        assertThat(publish(entry, null).statusCode()).isEqualTo(401);
        assertThat(publish(entry, "responsable:faux").statusCode()).isEqualTo(401);
        assertThat(http.send(HttpRequest.newBuilder(uri("/directory/v1/entries/x")).DELETE().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).isIn(401, 403);
    }

    @Test
    void readsAreOpen() throws Exception {
        HttpResponse<String> organization = get("/directory/v1/organization");

        assertThat(organization.statusCode()).isEqualTo(200);
        assertThat(organization.body()).contains(ORG_KEYS.publicKey().shortCode());
        assertThat(get("/directory/v1/entries/" + UUID.randomUUID()).statusCode()).isEqualTo(404);
        assertThat(get("/directory/v1/entries/" + UUID.randomUUID() + "/history").statusCode()).isEqualTo(404);
        assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path dir;

    @Test
    void configurationChecks() throws Exception {
        DirectoryConfiguration configuration = new DirectoryConfiguration();
        SecurityConfiguration security = new SecurityConfiguration();
        var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();

        assertThatThrownBy(() -> configuration.organizationKey(settings("p", null, null, null)))
                .hasMessageContaining("IMAGUNITY_DIRECTORY_ORGANIZATION_KEY");
        // Clé épinglée : l'empreinte vérifiée hors bande doit être celle de la clé installée.
        java.nio.file.Path pub = dir.resolve("organisation.pub.json");
        com.imagunity.directory.OrganizationPublicKey.write(pub, "chu-exemple", ORG_KEYS.publicKey());
        String code = ORG_KEYS.publicKey().shortCode();
        java.util.function.Function<String, DirectoryServerProperties> with = c -> settings("p", null, pub, c);
        assertThatThrownBy(() -> configuration.organizationKey(with.apply(null)))
                .hasMessageContaining("non confirmée").hasMessageContaining(code)
                .hasMessageContaining("IMAGUNITY_DIRECTORY_ORGANIZATION_CODE");
        assertThatThrownBy(() -> configuration.organizationKey(with.apply(
                com.imagunity.directory.HybridKeyPair.generate().publicKey().shortCode())))
                .as("empreinte d'une autre clé").hasMessageContaining("non confirmée");
        assertThat(configuration.organizationKey(with.apply(code)).organization()).isEqualTo("chu-exemple");
        assertThat(configuration.organizationKey(with.apply(" " + code.toLowerCase().replace("-", " ") + " "))
                .organization()).as("mise en forme indifférente").isEqualTo("chu-exemple");
        java.nio.file.Path file = dir.resolve("depot/mot-de-passe.txt");
        String generated = security.publisher(settings("", file, null, null), encoder)
                .loadUserByUsername("r").getPassword();
        assertThat(generated).startsWith("{bcrypt}");
        assertThat(encoder.matches(java.nio.file.Files.readString(file).strip(), generated)).isTrue();
        assertThat(java.nio.file.Files.getPosixFilePermissions(file)).hasSize(2);
        java.nio.file.Files.createDirectories(dir.resolve("bloque"));
        assertThatThrownBy(() -> security.publisher(settings("", dir.resolve("bloque"), null, null), encoder))
                .isInstanceOf(java.io.UncheckedIOException.class);
        String hash = encoder.encode("x");
        assertThat(security.publisher(settings(hash, null, null, null), encoder)
                .loadUserByUsername("r").getPassword()).isEqualTo(hash);
        assertThat(security.publisher(settings(null, dir.resolve("p.txt"), null, null),
                encoder).loadUserByUsername("r")).isNotNull();
    }

    /** Réglages du compte de dépôt « r » et de la clé de l'organisation ; les autres ont leur valeur par défaut. */
    private static DirectoryServerProperties settings(String password, java.nio.file.Path generated,
                                                      java.nio.file.Path key, String code) {
        return new DirectoryServerProperties(key, "r", password, generated, false, "lecteur", null, code, "", "",
                Duration.ofMinutes(10), Duration.ofMinutes(5));
    }
}
