package com.imagunity.directory.admin;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Json;
import com.imagunity.directory.MuteServer;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Appels de l'outil du responsable au service d'annuaire. */
class DirectoryCallsTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Organization ORGANIZATION = new Organization("grand-est", HybridKeyPair.generate());

    @Test
    void theResponsibleToolReadsTheVersionsOfTheLastSignedReport() throws Exception {
        HybridKeyPair keys = HybridKeyPair.generate();
        UUID box = UUID.randomUUID();
        BoxEntry entry = Json.read(ORGANIZATION.enroll(EnrollmentRequest.create(keys, null, box, "Box", Map.of(), NOW), NOW,
                Duration.ofDays(90), 1).payload(), BoxEntry.class, "e");
        String[] body = {null};
        int[] status = {404};
        String[] authorization = {null};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/directory/v1/configurations/reports/", exchange -> {
            authorization[0] = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] bytes = body[0] == null ? new byte[0] : body[0].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status[0], status[0] == 200 ? bytes.length : -1);
            if (status[0] == 200) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        try {
            DirectoryCalls calls = new DirectoryCalls("http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    () -> "responsable:secret");
            assertThat(calls.reportedProtocols(entry)).as("pas de compte rendu").isNull();
            assertThat(authorization[0]).startsWith("Basic ");
            status[0] = 200;
            body[0] = new ConfigurationReport(ConfigurationReport.TYPE, box, 0, null, 0, null, NOW,
                    List.of("iu1.0", "iu1.1")).sign(keys).toJson();
            assertThat(calls.reportedProtocols(entry)).containsExactly("iu1.0", "iu1.1");
            body[0] = new ConfigurationReport(ConfigurationReport.TYPE, box, 0, null, 0, null, NOW).sign(keys).toJson();
            assertThat(calls.reportedProtocols(entry)).as("compte rendu sans versions").isNull();
            body[0] = ConfigurationReport.of(box, 0, null, 0, null, NOW).sign(HybridKeyPair.generate()).toJson();
            assertThat(calls.reportedProtocols(entry)).as("signé par une autre clé").isNull();
            body[0] = ConfigurationReport.of(UUID.randomUUID(), 0, null, 0, null, NOW).sign(keys).toJson();
            assertThat(calls.reportedProtocols(entry)).as("d'une autre box").isNull();
            body[0] = "illisible";
            assertThat(calls.reportedProtocols(entry)).isNull();
        } finally {
            server.stop(0);
        }
    }

    /** Service d'annuaire qui sert toujours cette entrée. */
    private static HttpServer serving(SignedDocument entry) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/directory/v1/entries/", exchange -> {
            byte[] bytes = entry.toJson().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void theNextSerialComesOnlyFromAnEntrySignedByTheOrganization() throws Exception {
        UUID box = UUID.randomUUID();
        SignedDocument request = EnrollmentRequest.create(HybridKeyPair.generate(), null, box, "Box", Map.of(), NOW);
        HttpServer honest = serving(ORGANIZATION.enroll(request, NOW, Duration.ofDays(90), 7));
        // Numéro presque maximal, signé par une autre clé : repris, il rendrait la box impossible à révoquer.
        HttpServer forging = serving(new Organization(ORGANIZATION.id(), HybridKeyPair.generate())
                .enroll(request, NOW, Duration.ofDays(90), Long.MAX_VALUE - 1));
        try {
            assertThat(calls(honest).nextSerial(box, ORGANIZATION.id(), ORGANIZATION.publicKey())).isEqualTo(8);
            assertThatThrownBy(() -> calls(forging).nextSerial(box, ORGANIZATION.id(), ORGANIZATION.publicKey()))
                    .isInstanceOf(DirectoryException.class);
        } finally {
            honest.stop(0);
            forging.stop(0);
        }
    }

    private static DirectoryCalls calls(HttpServer server) {
        return new DirectoryCalls("http://127.0.0.1:" + server.getAddress().getPort(), () -> "responsable:secret");
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aMuteDirectoryDoesNotFreezeTheTool() throws Exception {
        SignedDocument document = EnrollmentRequest.create(HybridKeyPair.generate(), null, UUID.randomUUID(), "Box",
                Map.of(), NOW);
        for (String said : List.of("", "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{\"org")) {
            try (MuteServer server = new MuteServer(said)) {
                DirectoryCalls calls = new DirectoryCalls(server.url().toString(), () -> "responsable:secret",
                        Duration.ofSeconds(1));
                assertThatThrownBy(() -> calls.get("/directory/v1/entries", false)).isInstanceOf(IOException.class)
                        .hasMessage("Lecture : pas de réponse complète de l'annuaire après 1 s");
                assertThatThrownBy(() -> calls.post("/directory/v1/entries", document))
                        .isInstanceOf(IOException.class).hasMessageContaining("il a pu la recevoir");
            }
        }
        assertThatThrownBy(() -> new DirectoryCalls("http://127.0.0.1:1", () -> "responsable:secret")
                .get("/directory/v1/entries", false)).isInstanceOf(java.net.ConnectException.class);
    }
}
