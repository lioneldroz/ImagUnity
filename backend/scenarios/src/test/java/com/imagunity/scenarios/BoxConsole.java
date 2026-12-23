package com.imagunity.scenarios;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

    /** Paquets d'un transfert envoyé. */
    List<JsonNode> parts(String transferId) {
        return stream(getJson("/api/v1/transfers/" + transferId).path("parts")).toList();
    }

    /** Relance un transfert en échec depuis la console. */
    HttpResponse<String> retry(String transferId) {
        return post("/api/v1/transfers/" + transferId + "/retry", null);
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }
}
