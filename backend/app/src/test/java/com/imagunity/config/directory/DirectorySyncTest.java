package com.imagunity.config.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.imagunity.api.directory.EnrollmentProgress;
import com.imagunity.config.dicom.DeviceChecks;
import com.imagunity.configuration.CentralRules;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.TestRequest;
import com.imagunity.orchestration.BoxIdentity;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Lecture périodique de l'annuaire et de la configuration centrale. */
class DirectorySyncTest {

    private static final UUID SELF = UUID.randomUUID();
    private static final HybridKeyPair ORG_KEYS = HybridKeyPair.generate();
    private static final Organization ORG = new Organization("chu-exemple", ORG_KEYS);
    private static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void anUnexpectedErrorDoesNotEndThePeriodicSynchronization() {
        DirectoryClient client = new DirectoryClient(URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1));
        CentralRules rules = new CentralRules(UUID.randomUUID(), "chu-exemple", HybridKeyPair.generate().publicKey(),
                dir.resolve("configuration-centrale.json"), Clock.systemUTC(), Optional::empty);

        // Erreur imprévue dans chacune des deux lectures (ici, des dépendances absentes) : journalisée, jamais
        // propagée, sinon le planificateur annulerait toutes les lectures suivantes.
        // Erreur imprévue aussi dans l'envoi de la demande d'enrôlement (box sans annuaire local).
        AutomaticEnrollment broken = new AutomaticEnrollment(null, client, null, null, "Box", null, Clock.systemUTC(),
                new EnrollmentProgress("chu-exemple", "ABCD", "https://annuaire", false));
        assertThatCode(() -> new DirectorySync(null, client, null, Runnable::run, rules, null, broken, null, null,
                null).run()).doesNotThrowAnyException();
        assertThatCode(() -> new DirectorySync(null, client, null, Runnable::run, null, null, null, null, null, null)
                .run()).doesNotThrowAnyException();
    }

    @Test
    void aTestRequestFromTheResponsibleIsAnsweredInTheNextReport() throws Exception {
        Path file = dir.resolve("configuration-centrale.json");
        CentralRules rules = new CentralRules(SELF,
                ORG.id(), ORG_KEYS.publicKey(), file, CLOCK, Optional::empty);
        CentralConfiguration.Dicom d = new CentralConfiguration.Dicom(
                "IMAGUNITY_NORD", List.of(new CentralConfiguration.Node("pacs", "PACS",
                "10.2.0.15", 104, false, true)), List.of(), List.of());
        String configuration = ORG.signConfiguration(CentralConfiguration.draft(ORG.id(),
                CentralConfiguration.Target.of(List.of(SELF)), 1, NOW, null, null, null,
                null, d)).toJson();
        AtomicReference<String> request = new AtomicReference<>();
        List<String> reports = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = path.equals("/directory/v1/configurations")
                    ? "{\"organization\":\"chu-exemple\",\"configurations\":[" + configuration + "]}"
                    : path.equals("/directory/v1/test-requests/" + SELF) ? request.get() : null;
            if (path.equals("/directory/v1/configurations/reports")) {
                reports.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets
                        .UTF_8));
                body = "";
            }
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : bytes.length == 0 ? 201 : 200,
                    bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        try {
            DirectoryClient client = new DirectoryClient(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Duration.ofSeconds(2));
            List<String> echoes = new ArrayList<>();
            DeviceChecks devices = new DeviceChecks(rules::dicom, CLOCK, (host, port, called, calling) -> {
                        echoes.add(called);
                        return Optional.empty();
                    });
            rules.nodeChecks(devices::checks);
            TestRequests tests = new TestRequests(SELF, ORG.id(), ORG_KEYS.publicKey(), CLOCK);
            BoxIdentity identity = new BoxIdentity(SELF,
                    HybridKeyPair.generate());
            new DirectorySync(null, client, null, Runnable::run, rules, identity.keys(), null, devices, null, tests)
                    .run();
            assertThat(echoes).as("destination nouvelle : essayée").containsExactly("PACS");
            assertThat(reports).hasSize(1);
            new DirectorySync(null, client, null, Runnable::run, rules, identity.keys(), null, devices, null, tests)
                    .run();
            assertThat(echoes).as("rien de neuf").hasSize(1);
            assertThat(reports).hasSize(1);

            String id = TestRequest.verify(org(request, NOW), ORG.id(),
                    ORG_KEYS.publicKey(), NOW).id();
            new DirectorySync(null, client, null, Runnable::run, rules, identity.keys(), null, devices, null, tests)
                    .run();
            assertThat(echoes).as("demande d'essai : essayée de nouveau, tout de suite").hasSize(2);
            assertThat(reports).hasSize(2);
            assertThat(reports.getLast()).contains(id);
        } finally {
            server.stop(0);
        }
    }

    private static SignedDocument org(AtomicReference<String> holder, Instant now) {
        SignedDocument signed = ORG.signTestRequest(SELF, now);
        holder.set(signed.toJson());
        return signed;
    }
}
