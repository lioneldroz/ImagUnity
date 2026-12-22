package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.ProtocolException;
import com.imagunity.protocol.SignedMessage;
import com.imagunity.transport.TransportException;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/** Messages de cette box, signés par elle et chiffrés pour une box que l'annuaire permet de joindre. */
final class MessageSealer {

    private final UUID boxId;
    private final HybridKeyPair identity;
    private final IuDirectory directory;
    private final Clock clock;

    MessageSealer(UUID boxId, HybridKeyPair identity, IuDirectory directory, Clock clock) {
        this.boxId = boxId;
        this.identity = identity;
        this.directory = directory;
        this.clock = clock;
    }

    /** Enveloppe à déposer dans la file de {@code to}. */
    byte[] seal(UUID to, String type, String body) {
        IuDirectory.Partner partner = sendable(to);
        try {
            return SignedMessage.of(type, boxId, to, body, clock.instant()).seal(identity, partner.encryptionKey());
        } catch (ProtocolException e) {
            throw new TransportException("Message pour « " + partner.displayName() + " » : " + e.getMessage(), e);
        }
    }

    /**
     * Entrée d'une box à qui écrire : active, joignable d'après l'annuaire, avec clés de chiffrement et adresse de file.
     *
     * @throws TransportException sinon, avec le motif
     */
    IuDirectory.Partner sendable(UUID to) {
        IuDirectory.Partner partner = directory.partner(to).orElseThrow(() -> new TransportException(
                directory.refusal(boxId, to).orElse("Box " + to + " absente de l'annuaire")));
        if (!partner.active()) {
            throw new TransportException("Box « " + partner.displayName() + " » non active dans l'annuaire");
        }
        Optional<String> refusal = directory.refusal(boxId, to);
        if (refusal.isPresent()) {
            throw new TransportException(refusal.get());
        }
        if (partner.encryptionKey() == null || partner.address() == null) {
            throw new TransportException("Box « " + partner.displayName()
                    + " » sans clés de chiffrement ou sans adresse IU-T dans l'annuaire");
        }
        return partner;
    }
}
