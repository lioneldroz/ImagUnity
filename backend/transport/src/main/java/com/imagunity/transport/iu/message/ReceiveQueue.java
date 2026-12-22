package com.imagunity.transport.iu.message;

import com.imagunity.protocol.Codec;
import com.imagunity.transport.iu.relay.CapabilityKeys;
import java.net.URI;
import java.security.PrivateKey;

/**
 * File de réception de la box, à enregistrer (son identifiant de relève et sa clé sont secrets).
 *
 * @param relay    relais
 * @param sendId   identifiant de dépôt (publié dans l'annuaire)
 * @param recvId   identifiant de relève
 * @param queueKey clé privée Ed25519 de la file (PKCS#8, base64url)
 */
public record ReceiveQueue(String relay, String sendId, String recvId, String queueKey) {

    public QueueAddress address() {
        return new QueueAddress(URI.create(relay), sendId);
    }

    PrivateKey privateKey() {
        return CapabilityKeys.decode(queueKey);
    }

    /** Sans les secrets : ce texte peut finir dans un journal. */
    @Override
    public String toString() {
        return "ReceiveQueue[relay=" + relay + ", sendId=" + sendId + ", recvId=***, queueKey=***]";
    }

    public String toJson() {
        return Codec.json().writeValueAsString(this);
    }

    public static ReceiveQueue fromJson(String json) {
        return Codec.json().readValue(json, ReceiveQueue.class);
    }
}
