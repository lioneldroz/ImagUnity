package com.imagunity.directory.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.SignedDocument;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Commandes de l'outil du responsable : configuration centralisée signée et publiée, groupes de box. */
class ConfigurationCommandsTest {

    private static final Instant NOW = Instant.parse("2026-11-13T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID BOX = UUID.fromString("3f6c0d2e-8a8b-4b6e-9a51-0f6d3c2b1a00");

    @TempDir
    Path dir;

    private static CentralConfiguration.Priority priority() {
        return new CentralConfiguration.Priority(5, List.of(new CentralConfiguration.Rule("thorax", 1,
                Map.of("Modality", "CT", "SeriesDescription", "*THORAX*"), null, null)));
    }

    private static CentralConfiguration.Routing routing() {
        return new CentralConfiguration.Routing(List.of(new CentralConfiguration.Rule("chu", null,
                Map.of("InstitutionName", "CHU*"), Map.of(), List.of("box-b"))));
    }

    private static CentralConfiguration draft(CentralConfiguration.Target target, long sequence) {
        return CentralConfiguration.draft("chu-exemple", target, sequence, NOW, "responsable", "essai", priority(),
                routing());
    }

    @Test
    void theAdminToolSignsAndPublishesConfigurations() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Map<String, String> environment = Map.of(AdminTool.ORGANIZATION_PASSPHRASE, "phrase du responsable",
                AdminTool.ACCOUNT_VARIABLE, "responsable:secret");
        AdminTool admin = new AdminTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), CLOCK, environment);
        String keys = dir.resolve("org.json").toString();
        assertThat(admin.run(new String[] {"organisation-creer", "--organisation", "chu-exemple", "--cles", keys}))
                .isZero();
        Files.writeString(dir.resolve("brouillon.json"), draft(CentralConfiguration.Target.of(List.of(BOX)), 7)
                .toJson());
        Files.writeString(dir.resolve("brouillon-tous.json"), CentralConfiguration.draft("chu-exemple",
                CentralConfiguration.Target.everyone(), 8, NOW, null, null, new CentralConfiguration.Priority(null,
                        List.of()), null).toJson());
        out.reset();
        assertThat(admin.run(new String[] {"configuration-signer", "--cles", keys, "--brouillon",
                dir.resolve("brouillon.json").toString(), "--sortie", dir.resolve("refus.json").toString()}))
                .as("sans confirmation").isEqualTo(1);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("abandonnée");
        assertThat(dir.resolve("refus.json")).doesNotExist();
        AdminTool confirming = new AdminTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), CLOCK, environment,
                label -> label.startsWith("Signer") ? " OUI ".toCharArray() : null);
        assertThat(confirming.run(new String[] {"configuration-signer", "--cles", keys, "--brouillon",
                dir.resolve("brouillon.json").toString(), "--sortie", dir.resolve("config.json").toString()})).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("n° 7").contains("1 box").contains("thorax (1)")
                .contains("chu → [box-b]").contains("Document exact").contains("\"InstitutionName\"");
        assertThat(admin.run(new String[] {"configuration-signer", "--cles", keys, "--brouillon",
                dir.resolve("brouillon-tous.json").toString(), "--sortie", dir.resolve("tous.json").toString(),
                "--confirmer"})).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("toute l'organisation").contains("par défaut 5");
        KeyFiles.OrganizationPublicKey key = KeyFiles.readOrganizationPublic(Path.of(keys + ".pub.json"));
        SignedDocument signed = SignedDocument.fromJson(Files.readString(dir.resolve("config.json")));
        assertThat(CentralConfiguration.verify(signed, "chu-exemple", key.key(), CLOCK).sequence()).isEqualTo(7);

        java.util.List<String> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        int[] status = {201};
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/directory/v1/configurations", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(status[0], -1);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            String[] publish = {"configuration-publier", "--annuaire", url, "--configuration",
                    dir.resolve("config.json").toString()};
            assertThat(admin.run(publish)).isZero();
            assertThat(out.toString(StandardCharsets.UTF_8)).contains("Configuration publiée");
            status[0] = 200;
            assertThat(admin.run(publish)).isZero();
            assertThat(out.toString(StandardCharsets.UTF_8)).contains("déjà publiée");
            status[0] = 409;
            assertThat(admin.run(publish)).isEqualTo(1);
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("HTTP 409");
            assertThat(received).hasSize(3).allSatisfy(body -> assertThat(body).contains("\"payload\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theAdminToolEnrollsIntoGroups() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AdminTool admin = new AdminTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), CLOCK,
                Map.of(AdminTool.ORGANIZATION_PASSPHRASE, "phrase du responsable",
                        AdminTool.BOX_PASSPHRASE, "phrase de la box de test"));
        String keys = dir.resolve("org.json").toString();
        assertThat(admin.run(new String[] {"organisation-creer", "--organisation", "chu-exemple", "--cles", keys}))
                .isZero();
        assertThat(admin.run(new String[] {"box-demande", "--cles", dir.resolve("box.json").toString(), "--box-id",
                BOX.toString(), "--nom", "B", "--sortie", dir.resolve("d.json").toString()})).isZero();
        assertThat(admin.run(new String[] {"enroler", "--cles", keys, "--demande", dir.resolve("d.json").toString(),
                "--groupes", "urgences, imagerie-nord,", "--sortie", dir.resolve("e.json").toString()})).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("groupes [imagerie-nord, urgences]");
        assertThat(Files.readString(dir.resolve("e.json"))).contains("imagerie-nord");
        assertThat(admin.run(new String[] {"enroler", "--cles", keys, "--demande", dir.resolve("d.json").toString(),
                "--groupes", "Mauvais Nom", "--sortie", dir.resolve("f.json").toString()})).isEqualTo(1);
    }
}
