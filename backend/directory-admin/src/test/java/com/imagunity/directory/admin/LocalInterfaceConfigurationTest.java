package com.imagunity.directory.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Json;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.Organization;
import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.TestRequest;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Interface du responsable, onglet « Configuration des box » : document en vigueur, signature et publication. */
class LocalInterfaceConfigurationTest {

    private static final String PHRASE = "phrase du responsable assez longue";
    private static final Instant NOW = Instant.parse("2026-11-17T10:00:00Z");

    @TempDir
    Path dir;

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final HttpClient http = HttpClient.newHttpClient();
    private final HybridKeyPair orgKeys = HybridKeyPair.generate();
    private final Organization org = new Organization("chu-exemple", orgKeys);
    private final Organization partner = new Organization("bourgogne-fc", HybridKeyPair.generate());
    private final UUID nord = UUID.randomUUID();
    private final UUID sud = UUID.randomUUID();
    private final UUID revoked = UUID.randomUUID();
    private final UUID dijon = UUID.randomUUID();
    private final List<SignedDocument> entries = new CopyOnWriteArrayList<>();
    private final List<SignedDocument> configurations = new CopyOnWriteArrayList<>();
    private final List<SignedDocument> recognitions = new CopyOnWriteArrayList<>();
    private final List<SignedDocument> partnerEntries = new CopyOnWriteArrayList<>();
    private final AtomicInteger publishStatus = new AtomicInteger(201);
    private final AtomicInteger configurationsStatus = new AtomicInteger(200);
    private final AtomicInteger stateStatus = new AtomicInteger(200);
    private final HybridKeyPair nordKeys = HybridKeyPair.generate();
    private final java.util.concurrent.atomic.AtomicReference<String> nordReport = new java.util.concurrent.atomic
            .AtomicReference<>();
    private final List<String> testRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger testStatus = new AtomicInteger(201);
    private HttpServer directory;
    private LocalInterface ui;

    private SignedDocument entry(Organization o, UUID box, String name, List<String> groups) {
        return o.enroll(EnrollmentRequest.create(box.equals(nord) ? nordKeys : HybridKeyPair.generate(), box, name,
                        Map.of(), NOW), NOW,
                Duration.ofDays(90), 1, groups, name);
    }

    private static String list(String key, List<SignedDocument> documents) {
        return "{\"organization\":\"x\",\"" + key + "\":[" + String.join(",", documents.stream()
                .map(SignedDocument::toJson).toList()) + "]}";
    }

    @BeforeEach
    void start() throws IOException {
        entries.add(entry(org, nord, "Box Nord", List.of("imagerie")));
        entries.add(entry(org, sud, "Box Sud", List.of()));
        SignedDocument gone = entry(org, revoked, "Box retirée", List.of());
        entries.add(org.revoke(gone, NOW, "essai"));
        entries.add(SignedDocument.sign("{}", HybridKeyPair.generate()));
        Recognition.Partner p = new Recognition.Partner(partner.id(), partner.publicKey().encoded(),
                "https://annuaire.b.example", List.of("https://relais.b.example"));
        recognitions.add(org.recognize(p, new Recognition.Scope(List.of("*"), List.of("*")), NOW,
                Duration.ofDays(90)));
        partnerEntries.add(entry(partner, dijon, "Box Dijon", List.of()));
        partnerEntries.add(entry(org, UUID.randomUUID(), "Fausse", List.of()));
        // Document pour le groupe « imagerie », avec des règles de priorité qu'un document par box doit garder.
        configurations.add(org.signConfiguration(CentralConfiguration.draft(org.id(),
                CentralConfiguration.Target.groups(List.of("imagerie")), 4, NOW.minusSeconds(60), null, null,
                new CentralConfiguration.Priority(3, List.of()), null, null,
                new CentralConfiguration.History(3650, "22:00"))));
        configurations.add(SignedDocument.sign("{}", HybridKeyPair.generate()));
        directory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        directory.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            int status = 200;
            String body;
            if (path.equals("/directory/v1/entries")) {
                body = list("entries", entries);
            } else if (path.equals("/directory/v1/configurations") && method.equals("POST")) {
                status = publishStatus.get();
                SignedDocument document = SignedDocument.fromJson(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8));
                if (status == 201) {
                    configurations.add(document);
                }
                body = status == 422 ? "{\"detail\":\"Règle invalide : mot-clé inconnu\"}" : status == 500 ? "brut"
                        : "";
            } else if (path.equals("/directory/v1/configurations")) {
                status = configurationsStatus.get();
                body = list("configurations", configurations);
            } else if (path.equals("/directory/v1/test-requests") && method.equals("POST")) {
                status = testStatus.get();
                testRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                body = "";
            } else if (path.equals("/directory/v1/configurations/reports/" + nord) && nordReport.get() != null) {
                body = nordReport.get();
            } else if (path.equals("/admin/api/state")) {
                status = stateStatus.get();
                body = "{\"boxes\":[{\"boxId\":\"" + nord + "\",\"applied\":4,\"refused\":5,\"refusal\":\"règle\"},"
                        + "{\"boxId\":\"" + sud + "\"}]}";
            } else if (path.equals("/directory/v1/recognitions")) {
                body = list("recognitions", recognitions);
            } else if (path.endsWith("/entries")) {
                body = list("entries", partnerEntries);
            } else {
                status = 404;
                body = "";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        directory.start();
        KeyFiles.writePrivate(dir.resolve("org.json"), orgKeys, PHRASE.toCharArray());
        OrganizationPublicKey.write(LocalInterface.publicFile(dir.resolve("org.json")), org.id(),
                orgKeys.publicKey());
        LocalInterface.Accounts accounts = new LocalInterface.Accounts("responsable:depot");
        ui = LocalInterface.start(dir.resolve("org.json"), dir.resolve("codes.json"), new DirectoryCalls(
                "http://127.0.0.1:" + directory.getAddress().getPort(), accounts::get), 90, 0, clock,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), null, accounts);
    }

    @AfterEach
    void stop() {
        ui.close();
        directory.stop(0);
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ui.port() + path))
                .header("X-Jeton", ui.token());
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) {
        return Json.MAPPER.readTree(response.body());
    }

    private static String dicomBody(UUID box, String keyword, String phrase) {
        return "{\"boxId\":\"" + box + "\",\"motif\":\"PACS IRM\",\"phrase\":\"" + phrase + "\",\"dicom\":{"
                + "\"aet\":\"IMAGUNITY_NORD\",\"nodes\":[{\"name\":\"pacs-nord\",\"aet\":\"PACS_NORD\",\"host\":"
                + "\"10.2.0.15\",\"port\":104,\"source\":true,\"destination\":true}],\"outgoing\":[{\"name\":\"ct\","
                + "\"from\":[\"pacs-nord\"],\"and\":{\"" + keyword + "\":\"CT\"},\"to\":[\"" + UUID.randomUUID()
                + "\"]}],\"incoming\":[{\"name\":\"tout\",\"to\":[\"pacs-nord\"]}]}}";
    }

    @Test
    void eachBoxShowsItsConfigurationAndTheBoxesARouteCanName() throws Exception {
        JsonNode c = json(call("GET", "/api/configurations", null));
        assertThat(c.path("prochainNumero").asLong()).isEqualTo(5);
        JsonNode boxes = c.path("box");
        assertThat(boxes).hasSize(2);
        JsonNode first = boxes.get(0).path("boxId").asString().equals(nord.toString()) ? boxes.get(0) : boxes.get(1);
        JsonNode other = first == boxes.get(0) ? boxes.get(1) : boxes.get(0);
        assertThat(first.path("numero").asLong()).isEqualTo(4);
        assertThat(first.path("cible").asString()).isEqualTo("groupes imagerie");
        assertThat(first.path("priorite").asBoolean()).isTrue();
        assertThat(first.path("appliquee").asLong()).isEqualTo(4);
        assertThat(first.path("refus").asString()).isEqualTo("règle");
        assertThat(other.path("numero").asLong()).isZero();
        assertThat(other.path("cible").isNull()).isTrue();
        assertThat(c.path("destinations").findValuesAsString("nom")).containsExactlyInAnyOrder("Box Nord", "Box Sud",
                "Box Dijon");

        // Comptes rendus et annuaire du partenaire facultatifs ; configurations illisibles : refus.
        stateStatus.set(500);
        recognitions.clear();
        JsonNode reduced = json(call("GET", "/api/configurations", null));
        assertThat(reduced.path("destinations")).hasSize(2);
        configurationsStatus.set(404);
        assertThat(json(call("GET", "/api/configurations", null)).path("prochainNumero").asLong()).isEqualTo(1);
        configurationsStatus.set(500);
        assertThat(call("GET", "/api/configurations", null).statusCode()).isEqualTo(502);
    }

    @Test
    void theConfigurationIsSignedForThisBoxAloneAndKeepsTheRules() throws Exception {
        HttpResponse<String> published = call("POST", "/api/configuration", dicomBody(nord, "Modality", PHRASE));
        assertThat(published.statusCode()).as(published.body()).isEqualTo(200);
        assertThat(json(published).path("message").asString()).contains("n° 5").contains("« Box Nord »");
        SignedDocument last = configurations.getLast();
        CentralConfiguration c = CentralConfiguration.verify(last, org.id(), orgKeys.publicKey(), clock);
        assertThat(c.target().boxes()).containsExactly(nord);
        assertThat(c.sequence()).isEqualTo(5);
        assertThat(c.comment()).isEqualTo("PACS IRM");
        assertThat(c.priority().defaultPriority()).as("règles du document en vigueur gardées").isEqualTo(3);
        assertThat(c.history()).as("durée de conservation gardée")
                .isEqualTo(new CentralConfiguration.History(3650, "22:00"));
        assertThat(c.dicom().aet()).isEqualTo("IMAGUNITY_NORD");
        assertThat(c.dicom().incoming()).hasSize(1);

        assertThat(call("POST", "/api/configuration", dicomBody(nord, "Modality", "fausse phrase")).statusCode())
                .isEqualTo(403);
        publishStatus.set(422);
        assertThat(call("POST", "/api/configuration", dicomBody(nord, "Modalite", PHRASE)).body())
                .contains("Publication refusée par l'annuaire : Règle invalide : mot-clé inconnu");
        publishStatus.set(500);
        assertThat(call("POST", "/api/configuration", dicomBody(nord, "Modality", PHRASE)).body())
                .contains("brut");
        publishStatus.set(201);
        assertThat(call("POST", "/api/configuration", dicomBody(revoked, "Modality", PHRASE)).statusCode())
                .as("box révoquée").isEqualTo(404);
        assertThat(call("POST", "/api/configuration", "{\"boxId\":\"" + sud + "\",\"phrase\":\"" + PHRASE + "\"}")
                .body()).contains("absente");
        assertThat(call("POST", "/api/configuration", "{\"boxId\":\"" + sud + "\",\"dicom\":{\"nodes\":\"x\"}}")
                .body()).contains("illisible");
        assertThat(call("POST", "/api/configuration", "{\"boxId\":\"" + sud + "\",\"phrase\":\"" + PHRASE
                + "\",\"dicom\":{\"nodes\":[{\"name\":\"x\",\"aet\":\"X\",\"source\":false,\"destination\":false}]}}")
                .body()).as("forme refusée avant la signature").contains("ni source ni destination");
        HttpResponse<String> forSud = call("POST", "/api/configuration", "{\"boxId\":\"" + sud + "\",\"phrase\":\""
                + PHRASE + "\",\"dicom\":{\"nodes\":[{\"name\":\"ct\",\"aet\":\"CT\",\"source\":true}]}}");
        assertThat(forSud.statusCode()).as(forSud.body()).isEqualTo(200);
        CentralConfiguration sudConfiguration = CentralConfiguration.verify(configurations.getLast(), org.id(),
                orgKeys.publicKey(), clock);
        assertThat(sudConfiguration.priority()).as("aucun document en vigueur").isNull();
        assertThat(sudConfiguration.comment()).isNull();
    }

    @Test
    void eachDeviceShowsWhatTheBoxSeesOfIt() throws Exception {
        assertThat(call("POST", "/api/configuration", dicomBody(nord, "Modality", PHRASE)).statusCode()).isEqualTo(200);
        JsonNode before = nordBox();
        assertThat(before.path("appareils").isEmpty()).as("pas encore de compte rendu").isTrue();
        nordReport.set(ConfigurationReport.of(nord, 5, NOW, 0, null, NOW).withNodes(List.of(
                new NodeCheck("pacs-nord", NOW, "connexion refusée", NOW, null, null))).sign(nordKeys).toJson());
        JsonNode devices = nordBox().path("appareils");
        assertThat(devices.path("le").asString()).isEqualTo(NOW.toString());
        assertThat(devices.path("noeuds").path("pacs-nord").path("echoError").asString())
                .isEqualTo("connexion refusée");
        assertThat(devices.path("noeuds").path("pacs-nord").has("refusedAt")).isFalse();
        nordReport.set(ConfigurationReport.of(nord, 5, NOW, 0, null, NOW).withNodes(List.of(
                new NodeCheck("pacs-nord", NOW, null, null, null, null))).sign(HybridKeyPair.generate()).toJson());
        assertThat(nordBox().path("appareils").isEmpty()).as("signé par une autre clé : ignoré").isTrue();
        nordReport.set("pas du json");
        assertThat(nordBox().path("appareils").isEmpty()).isTrue();
    }

    @Test
    void aFictitiousExamShowsTheRouteItWouldFollow() throws Exception {
        String dicom = "\"dicom\":{\"nodes\":[{\"name\":\"pacs-nord\",\"aet\":\"PACS_NORD\",\"source\":true}]}";
        JsonNode sent = json(call("POST", "/api/configuration/essai", "{" + dicom + ",\"sens\":\"envoi\","
                + "\"de\":\"pacs-nord\",\"aetAppele\":\"IU\",\"champs\":\"Modality=CT; SeriesDescription=THORAX ;\"}"));
        assertThat(sent.path("route").asString()).isEqualTo("ct");
        assertThat(sent.path("rang").asInt()).isEqualTo(1);
        assertThat(sent.path("vers").get(0).asString()).isEqualTo("pacs-nord/IU");
        JsonNode none = json(call("POST", "/api/configuration/essai", "{" + dicom + ",\"de\":\"pacs-nord\","
                + "\"champs\":\"Modality=MR\"}"));
        assertThat(none.path("route").isNull()).isTrue();
        JsonNode received = json(call("POST", "/api/configuration/essai", "{" + dicom + ",\"sens\":\"reception\","
                + "\"de\":\"" + sud + "\"}"));
        assertThat(received.path("vers").get(0).asString()).isEqualTo(sud.toString());
        assertThat(json(call("POST", "/api/configuration/essai", "{" + dicom + ",\"sens\":\"reception\"}"))
                .path("vers").get(0).asString()).as("toute box").isEqualTo("null");
        assertThat(call("POST", "/api/configuration/essai", "{" + dicom + ",\"champs\":\"Inconnu=1\"}").body())
                .contains("mot-clé DICOM inconnu");
        assertThat(call("POST", "/api/configuration/essai", "{" + dicom + ",\"champs\":\"Modality\"}").body())
                .contains("Mot-clé=valeur");
        assertThat(call("POST", "/api/configuration/essai", "{" + dicom + ",\"sens\":\"reception\",\"de\":\"x\"}")
                .statusCode()).isEqualTo(422);
        assertThat(call("POST", "/api/configuration/essai", "{\"dicom\":{\"nodes\":\"x\"}}").body())
                .contains("illisible");
        assertThat(call("POST", "/api/configuration/essai", "{}").body()).contains("absente");
    }

    @Test
    void theOrganisationFolderIsBackedUpAndChangesAreSpotted() throws Exception {
        JsonNode before = json(call("GET", "/api/etat", null)).path("sauvegarde");
        assertThat(before.has("le")).as("jamais sauvegardé").isFalse();
        assertThat(before.path("modifies")).hasSize(2);
        java.nio.file.Files.writeString(dir.resolve("codes.json"), "{\"codes\":[]}");
        JsonNode archive = json(call("POST", "/api/sauvegarde", "{}"));
        assertThat(archive.path("nom").asString()).isEqualTo("imagunity-sauvegarde-chu-exemple-2026-11-17.zip");
        Map<String, byte[]> files = new java.util.TreeMap<>();
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(
                java.util.Base64.getDecoder().decode(archive.path("contenu").asString())))) {
            for (java.util.zip.ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                files.put(e.getName(), zip.readAllBytes());
            }
        }
        assertThat(files).containsOnlyKeys("org.json", "org.json.pub.json", "codes.json", "LISEZMOI.txt");
        assertThat(files.get("org.json")).isEqualTo(java.nio.file.Files.readAllBytes(dir.resolve("org.json")));
        JsonNode after = json(call("GET", "/api/etat", null)).path("sauvegarde");
        assertThat(after.path("le").asString()).isEqualTo(NOW.toString());
        assertThat(after.path("modifies")).isEmpty();
        java.nio.file.Files.writeString(dir.resolve("codes.json"), "{\"codes\":[1]}");
        assertThat(json(call("GET", "/api/etat", null)).path("sauvegarde").path("modifies").get(0).asString())
                .isEqualTo("codes.json");
        java.nio.file.Files.writeString(dir.resolve("sauvegarde.json"), "illisible");
        assertThat(json(call("GET", "/api/etat", null)).path("sauvegarde").has("le")).isFalse();
    }

    @Test
    void testNowIsSignedForTheBoxAndItsAnswerIsShown() throws Exception {
        HttpResponse<String> asked = call("POST", "/api/essai-connexion", "{\"boxId\":\"" + nord + "\",\"phrase\":\""
                + PHRASE + "\"}");
        assertThat(asked.statusCode()).as(asked.body()).isEqualTo(200);
        String id = json(asked).path("id").asString();
        assertThat(json(asked).path("message").asString()).contains("« Box Nord »");
        TestRequest sent = TestRequest.verify(SignedDocument.fromJson(testRequests.getLast()), org.id(),
                orgKeys.publicKey(), NOW);
        assertThat(sent.boxId()).isEqualTo(nord);
        assertThat(sent.id()).isEqualTo(id);

        assertThat(call("POST", "/api/configuration", dicomBody(nord, "Modality", PHRASE)).statusCode()).isEqualTo(200);
        nordReport.set(ConfigurationReport.of(nord, 5, NOW, 0, null, NOW).withNodes(List.of(new NodeCheck("pacs-nord",
                NOW, null, null, null, null))).withAnswered(id).sign(nordKeys).toJson());
        assertThat(nordBox().path("appareils").path("essai").asString()).isEqualTo(id);

        assertThat(call("POST", "/api/essai-connexion", "{\"boxId\":\"" + nord + "\",\"phrase\":\"fausse\"}")
                .statusCode()).isEqualTo(403);
        assertThat(call("POST", "/api/essai-connexion", "{\"boxId\":\"" + revoked + "\",\"phrase\":\"" + PHRASE
                + "\"}").statusCode()).as("box révoquée").isEqualTo(404);
        testStatus.set(404);
        assertThat(call("POST", "/api/essai-connexion", "{\"boxId\":\"" + nord + "\",\"phrase\":\"" + PHRASE
                + "\"}").body()).contains("mettez-le à jour");
        testStatus.set(500);
        assertThat(call("POST", "/api/essai-connexion", "{\"boxId\":\"" + nord + "\",\"phrase\":\"" + PHRASE
                + "\"}").body()).contains("HTTP 500");
    }

    private JsonNode nordBox() throws Exception {
        for (JsonNode b : json(call("GET", "/api/configurations", null)).path("box")) {
            if (b.path("boxId").asString().equals(nord.toString())) {
                return b;
            }
        }
        throw new AssertionError("Box Nord absente");
    }

    @Test
    void theHistoryDurationIsShownAndChanged() throws Exception {
        JsonNode box = json(call("GET", "/api/configurations", null)).path("box").get(0);
        assertThat(box.path("nom").asString()).isEqualTo("Box Nord");
        assertThat(box.path("historique").path("keepDays").asInt()).isEqualTo(3650);

        String body = dicomBody(nord, "Modality", PHRASE);
        String prefix = body.substring(0, body.length() - 1) + ",\"history\":";
        assertThat(call("POST", "/api/configuration", prefix + "{\"keepDays\":90,\"purgeAt\":\"01:15\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(CentralConfiguration.verify(configurations.getLast(), org.id(), orgKeys.publicKey(), clock).history())
                .isEqualTo(new CentralConfiguration.History(90, "01:15"));

        assertThat(call("POST", "/api/configuration", prefix + "{\"keepDays\":3}}").body())
                .contains("de 30 à 7300 jours");
        assertThat(call("POST", "/api/configuration", prefix + "\"dix ans\"}").body())
                .contains("Conservation de l'historique illisible");
    }
}
