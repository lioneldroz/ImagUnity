package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.Codec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Client IU-MSG (spécification § 8.2) : un appel par opération, requêtes signées. Erreurs réseau en
 * {@link IOException} (à réessayer), refus du relais en {@link RelayRefusedException}.
 */
public final class IuMsgClient {

    private static final String BASE = "/iu/v1/queues";
    /** Relève : 20 messages au plus de 72 Kio, en base64 dans du JSON ; marge comprise. */
    static final int MAX_POLL_RESPONSE = 4 * 1024 * 1024;

    private final RelayHttp http;

    public IuMsgClient(HttpClient http, Clock clock) {
        this.http = new RelayHttp(http, clock, Duration.ofMinutes(2));
    }

    /**
     * Identifiants d'une file.
     *
     * @param sendId identifiant de dépôt (publié)
     * @param recvId identifiant de relève (secret de la box)
     */
    public record Ids(String sendId, String recvId) {
    }

    /**
     * Message relevé.
     *
     * @param messageId  identifiant attribué par le relais (pour l'acquitter)
     * @param receivedAt dépôt sur le relais
     * @param envelope   enveloppe chiffrée
     */
    public record Received(String messageId, Instant receivedAt, byte[] envelope) {
    }

    /** Crée une file sur ce relais (requête de dépôt, signée par l'identité de la box). */
    public Ids createQueue(URI relay, UUID boxId, HybridKeyPair identity, PublicKey queueKey) throws IOException {
        return createQueue(relay, boxId, identity, queueKey, null);
    }

    /**
     * Crée une file de réception.
     *
     * @param sendId identifiant de dépôt réservé par la box et publié dans son entrée d'annuaire, ou {@code null}
     *               pour un identifiant tiré par le relais
     */
    public Ids createQueue(URI relay, UUID boxId, HybridKeyPair identity, PublicKey queueKey, String sendId)
            throws IOException {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("suite", "IU1");
        fields.put("queueKey", Codec.base64Url(queueKey.getEncoded()));
        if (sendId != null) {
            fields.put("sendId", sendId);
        }
        byte[] body = Codec.json().writeValueAsBytes(fields);
        HttpRequest request = http.deposit(RelayUrl.normalize(relay), "POST", BASE, body, boxId, identity)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return RelayHttp.parse(http.send(request, 201), IuMsgClient::ids);
    }

    /** Dépose une enveloppe dans la file d'une autre box. */
    public String deposit(QueueAddress to, UUID boxId, HybridKeyPair identity, byte[] envelope) throws IOException {
        String path = BASE + "/" + to.sendId() + "/messages";
        HttpRequest request = http.deposit(RelayUrl.normalize(to.relay()), "POST", path, envelope, boxId, identity)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(envelope)).build();
        return RelayHttp.parse(http.send(request, 202), node -> node.get("messageId").asString());
    }

    /** Relève les messages en attente, en attendant au plus {@code wait} s'il n'y en a aucun. */
    public List<Received> receive(URI relay, String recvId, PrivateKey queueKey, Duration wait) throws IOException {
        String path = BASE + "/" + recvId + "/messages";
        RelayHttp.Response response = http.exchange(http.longPoll(RelayUrl.normalize(relay), path, recvId, queueKey,
                wait).build(), MAX_POLL_RESPONSE);
        if (response.status() == 204) {
            return List.of();
        }
        if (response.status() != 200) {
            throw RelayHttp.refused(response.status(), response.body());
        }
        return RelayHttp.parse(response.body(), messages -> messages.valueStream()
                .map(m -> new Received(m.get("messageId").asString(), Instant.parse(m.get("receivedAt").asString()),
                        Codec.fromBase64Url(m.get("content").asString(), "Message")))
                .toList());
    }

    /** Acquitte (supprime) un message relevé. */
    public void ack(URI relay, String recvId, PrivateKey queueKey, String messageId) throws IOException {
        String path = BASE + "/" + recvId + "/messages/" + messageId;
        http.send(http.capability(RelayUrl.normalize(relay), "DELETE", path, null, recvId, queueKey).DELETE().build(),
                204);
    }

    /** Renouvelle les identifiants de la file (à republier dans l'annuaire). */
    public Ids rotate(URI relay, String recvId, PrivateKey queueKey) throws IOException {
        String path = BASE + "/" + recvId + "/rotate";
        return RelayHttp.parse(http.send(http.capability(RelayUrl.normalize(relay), "POST", path, null, recvId,
                queueKey).POST(HttpRequest.BodyPublishers.noBody()).build(), 200), IuMsgClient::ids);
    }

    private static Ids ids(JsonNode node) {
        return new Ids(node.get("sendId").asString(), node.get("recvId").asString());
    }
}
