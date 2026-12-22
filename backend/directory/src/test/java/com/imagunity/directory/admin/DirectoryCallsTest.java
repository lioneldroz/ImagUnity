package com.imagunity.directory.admin;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Json;
import com.imagunity.directory.Organization;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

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
}
