package com.imagunity.transport.iu.file;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Suite;
import com.imagunity.protocol.Codec;
import com.imagunity.transport.iu.relay.RelayHttp;
import com.imagunity.transport.iu.relay.RelayRefusedException;
import com.imagunity.transport.iu.relay.RelayUrl;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Client IU-FILE (spécification § 6.2) : un appel par opération, requêtes signées. Les erreurs réseau remontent en
 * {@link IOException} (à réessayer) ; les refus du relais en {@link RelayRefusedException}.
 */
public final class IuFileClient {

    private static final String BASE = "/iu/v1/chunks";

    private final URI relay;
    private final RelayHttp http;

    /** @param relay adresse du relais, par exemple {@code https://relais-1.org.example} */
    public IuFileClient(URI relay, HttpClient http, Clock clock) {
        this.relay = RelayUrl.normalize(relay);
        this.http = new RelayHttp(http, clock, Duration.ofMinutes(5));
    }

    public URI relay() {
        return relay;
    }

    /**
     * Morceau créé.
     *
     * @param senderId     identifiant de l'émetteur
     * @param recipientIds identifiants de retrait, dans l'ordre des clés de retrait
     */
    public record Created(String senderId, List<String> recipientIds) {
    }

    /** État d'un morceau vu par l'émetteur. */
    public record State(boolean uploaded, int recipientsAcked, int recipients) {
    }

    /** Crée un morceau (requête de dépôt, signée par l'identité de la box). */
    public Created create(UUID boxId, HybridKeyPair identity, int size, String digest, PublicKey senderKey,
                          List<PublicKey> recipientKeys, Duration ttl) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("suite", Suite.ID);
        body.put("size", size);
        body.put("digest", digest);
        body.put("senderKey", Codec.base64Url(senderKey.getEncoded()));
        body.put("recipientKeys", recipientKeys.stream().map(k -> Codec.base64Url(k.getEncoded())).toList());
        body.put("ttl", ttl.toSeconds());
        byte[] json = Codec.json().writeValueAsBytes(body);
        HttpRequest request = http.deposit(relay, "POST", BASE, json, boxId, identity)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json)).build();
        return RelayHttp.parse(http.send(request, 201), created -> new Created(created.get("senderId").asString(),
                created.get("recipientIds").valueStream().map(JsonNode::asString).toList()));
    }

    /** Téléverse le contenu d'un morceau. */
    public void upload(String senderId, PrivateKey senderKey, byte[] chunk) throws IOException {
        String path = BASE + "/" + senderId;
        http.send(http.capability(relay, "PUT", path, chunk, senderId, senderKey)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk)).build(), 204);
    }

    /**
     * Télécharge un morceau ; une coupure en cours de route reprend où elle s'était arrêtée ({@code Range}).
     *
     * @param wait attente longue si le morceau n'est pas encore téléversé (plafonnée par le relais)
     * @throws RelayRefusedException 425 si le morceau n'est toujours pas téléversé
     */
    public byte[] download(String recipientId, PrivateKey key, int expectedSize, Duration wait) throws IOException {
        String path = BASE + "/" + recipientId;
        ByteArrayOutputStream received = new ByteArrayOutputStream(expectedSize);
        int interruptions = 0;
        while (true) {
            HttpRequest.Builder request = http.longPoll(relay, path, recipientId, key, wait);
            if (received.size() > 0) {
                request.header("Range", "bytes=" + received.size() + "-");
            }
            HttpResponse<InputStream> response = http.open(request.build());
            try (InputStream body = response.body()) {
                int expected = received.size() > 0 ? 206 : 200;
                if (response.statusCode() != expected) {
                    throw RelayHttp.refused(response.statusCode(),
                            RelayHttp.bounded(body, RelayHttp.MAX_SMALL_RESPONSE));
                }
                RelayHttp.copyWatched(body, received, expectedSize, "Morceau plus long qu'annoncé : abandonné");
                return received.toByteArray();
            } catch (IOException e) {
                if (e instanceof RelayHttp.Stalled || ++interruptions > 5) {
                    throw e;
                }
                // reprise au même endroit, avec une nouvelle requête signée
            }
        }
    }

    /** Acquitte un retrait : le relais révoque l'accès et supprime le morceau quand tous ont acquitté. */
    public void ack(String recipientId, PrivateKey key) throws IOException {
        String path = BASE + "/" + recipientId + "/ack";
        http.send(http.capability(relay, "POST", path, null, recipientId, key)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), 204);
    }

    /** Supprime un morceau (émetteur). */
    public void delete(String senderId, PrivateKey key) throws IOException {
        String path = BASE + "/" + senderId;
        http.send(http.capability(relay, "DELETE", path, null, senderId, key).DELETE().build(), 204);
    }

    /** État d'un morceau (émetteur). */
    public State state(String senderId, PrivateKey key) throws IOException {
        String path = BASE + "/" + senderId;
        return RelayHttp.parse(http.send(http.capability(relay, "GET", path, null, senderId, key).GET().build(), 200),
                state -> new State(state.get("uploaded").asBoolean(), state.get("recipientsAcked").asInt(),
                        state.get("recipients").asInt()));
    }
}
