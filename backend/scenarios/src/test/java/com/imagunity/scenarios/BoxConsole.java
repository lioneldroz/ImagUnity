package com.imagunity.scenarios;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import tools.jackson.databind.JsonNode;

/** API de la console d'une box, appelée avec le compte de l'opérateur. */
final class BoxConsole {

    static final String USER = "operateur";
    static final String PASSWORD = "console-scenario";
    private static final String HEADER = "X-ImagUnity-Console";

    private final URI url;

    BoxConsole(URI url) {
        this.url = url;
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(url.resolve(path))
                .header("Authorization", Http.basic(USER + ":" + PASSWORD));
    }

    HttpResponse<String> get(String path) {
        return Http.send(request(path).GET());
    }

    HttpResponse<String> post(String path, String json) {
        return Http.send(request(path).header(HEADER, "1").header("Content-Type", "application/json")
                .POST(json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json)));
    }

    private JsonNode getJson(String path) {
        HttpResponse<String> response = get(path);
        if (response.statusCode() != 200) {
            throw new IllegalStateException(path + " : " + response.statusCode() + " " + response.body());
        }
        return Http.json(response.body());
    }

    /** Identifiant de la box dans l'annuaire. */
    UUID boxId() {
        return UUID.fromString(getJson("/api/v1/directory").path("boxId").asString());
    }

    /** Cette box vue par l'annuaire de la box courante. */
    Optional<JsonNode> directoryView(UUID other) {
        return stream(getJson("/api/v1/directory").path("boxes"))
                .filter(b -> other.toString().equals(b.path("boxId").asString())).findFirst();
    }

    /** Numéro de la configuration centrale que la box applique (0 : aucune). */
    long configurationSequence() {
        return getJson("/api/v1/configuration").path("sequence").asLong();
    }

    /** Vrai si un partenaire de cette box est lié (poignée de main signée) à la box {@code other}. */
    boolean peerBoundTo(UUID other) {
        return stream(getJson("/api/v1/peers")).anyMatch(p -> other.toString().equals(p.path("boxId").asString()));
    }

    /** Transferts envoyés de cette étude, du plus récent au plus ancien. */
    List<JsonNode> sent(String studyUid) {
        return stream(getJson("/api/v1/transfers?limit=500"))
                .filter(t -> studyUid.equals(t.path("studyInstanceUid").asString())).toList();
    }

    /** Transfert envoyé de cette étude, s'il existe (le plus récent). */
    Optional<JsonNode> sentTransfer(String studyUid) {
        return sent(studyUid).stream().findFirst();
    }

    /** État du transfert envoyé de cette étude, ou {@code null}. */
    String sentState(String studyUid) {
        return sentTransfer(studyUid).map(t -> t.path("state").asString()).orElse(null);
    }

    /** Transfert reçu de cette étude, s'il existe. */
    Optional<JsonNode> receivedTransfer(String studyUid) {
        return stream(getJson("/api/v1/inbound-transfers?limit=500"))
                .filter(t -> studyUid.equals(t.path("studyInstanceUid").asString())).findFirst();
    }

    String receivedState(String studyUid) {
        return receivedTransfer(studyUid).map(t -> t.path("state").asString()).orElse(null);
    }

    /** PACS que cette étude reçue attend, vide si aucun. */
    String awaitedPacs(String studyUid) {
        return receivedTransfer(studyUid).map(t -> t.path("pacsWait").path("pacs").asString("")).orElse("");
    }

    /** Paquets d'un transfert envoyé. */
    List<JsonNode> parts(String transferId) {
        return stream(getJson("/api/v1/transfers/" + transferId).path("parts")).toList();
    }

    /** Motif d'échec du dernier transfert envoyé de cette étude. */
    String sentError(String studyUid) {
        return sentTransfer(studyUid).orElseThrow().path("errorMessage").asString();
    }

    /** Attend que l'étude soit partie en un seul transfert, dans cet état. */
    void awaitSent(String studyUid, String state) {
        awaitSent(studyUid, state, 1);
    }

    /** Attend que l'étude soit partie en {@code count} transferts, tous dans cet état. */
    void awaitSent(String studyUid, String state, int count) {
        awaitSent(studyUid, state, count, Waits.TIMEOUT);
    }

    void awaitSent(String studyUid, String state, int count, Duration timeout) {
        Waits.await(() -> {
            List<JsonNode> sent = sent(studyUid);
            return sent.size() == count && sent.stream().allMatch(t -> state.equals(t.path("state").asString()));
        }, () -> count + " transfert(s) " + state + " attendu(s) pour l'étude " + studyUid + ", trouvé : "
                + sent(studyUid).stream().map(t -> t.path("destination").asString() + " " + t.path("state").asString()
                        + " " + t.path("errorMessage").asString("")).toList(), timeout);
    }

    /** L'opérateur relance le dernier transfert envoyé de cette étude ; rend le statut HTTP. */
    int retry(String studyUid) {
        String transferId = sentTransfer(studyUid).orElseThrow().path("id").asString();
        return post("/api/v1/transfers/" + transferId + "/retry", null).statusCode();
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }
}
