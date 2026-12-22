package com.imagunity.relay.queues;

import com.imagunity.directory.Suite;
import com.imagunity.protocol.Codec;
import com.imagunity.relay.RelayProperties;
import com.imagunity.relay.access.CapabilityKeys;
import com.imagunity.relay.common.LongPoll;
import com.imagunity.relay.common.OpaqueIds;
import com.imagunity.relay.common.RelayException;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;

/**
 * Règles d'IU-MSG (spécification § 8.2) : files de réception, dépôt réservé aux box actives, relève par attente
 * longue, acquittement, renouvellement, expiration.
 */
public final class QueueService {

    private static final System.Logger LOG = System.getLogger(QueueService.class.getName());
    /** Taille maximale d'une enveloppe : contenu de 64 Kio, plus en-tête et étiquette. */
    static final int MAX_ENVELOPE = 72 * 1024;
    static final int MAX_PENDING = 10_000;
    /** Part d'une file qu'une seule box émettrice peut occuper : elle ne peut pas la remplir pour les autres. */
    static final int MAX_PENDING_PER_SENDER = 2_000;
    static final int BATCH = 20;

    /**
     * Création demandée par une box.
     *
     * @param suite    {@code IU1}
     * @param queueKey clé publique Ed25519 de la file (X.509, base64url)
     * @param sendId   identifiant de dépôt réservé par la box et publié dans son entrée d'annuaire signée, ou
     *                 {@code null} pour un identifiant tiré par le relais
     */
    public record CreateRequest(String suite, String queueKey, String sendId) {

        public CreateRequest(String suite, String queueKey) {
            this(suite, queueKey, null);
        }
    }

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{43}");

    /** Identifiants d'une file. */
    public record Ids(String sendId, String recvId) {
    }

    /** Message déposé. */
    public record Deposited(String messageId) {
    }

    /** Message rendu à la relève. */
    public record Delivered(String messageId, Instant receivedAt, String content) {
    }

    private final QueueStore store;
    private final RelayProperties properties;
    private final Clock clock;
    private final LongPoll polling;
    private final ReservedQueues reserved;

    public QueueService(QueueStore store, RelayProperties properties, Clock clock, ReservedQueues reserved) {
        this.store = store;
        this.properties = properties;
        this.clock = clock;
        this.polling = new LongPoll(clock, properties.maxWait());
        this.reserved = reserved;
    }

    public Ids create(UUID boxId, CreateRequest request) {
        if (request == null || !Suite.ID.equals(request.suite())) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Suite non prise en charge");
        }
        CapabilityKeys.decode(request.queueKey());
        Optional<Ids> repeated = repeated(boxId, request);
        if (repeated.isPresent()) {
            return repeated.get();
        }
        if (store.countOf(boxId) >= properties.maxQueuesPerBox()) {
            throw new RelayException(HttpStatus.INSUFFICIENT_STORAGE, "Nombre maximal de files de cette box atteint");
        }
        if (request.sendId() != null) {
            requireReserved(boxId, request.sendId());
        }
        Ids ids = new Ids(request.sendId() == null ? OpaqueIds.capability() : request.sendId(), OpaqueIds.capability());
        try {
            store.create(new QueueStore.Queue(ids.recvId(), ids.sendId(), boxId, request.queueKey(), clock.instant()));
        } catch (DuplicateKeyException e) {
            // Identifiant pris entre-temps : par la même demande, répétée en même temps, ou par une autre box.
            return repeated(boxId, request).orElseThrow(() -> new RelayException(HttpStatus.CONFLICT,
                    "File déjà créée"));
        }
        return ids;
    }

    /**
     * Même box, même adresse réservée : demande répétée (réponse perdue, ou box arrêtée avant d'avoir enregistré sa
     * file). La file et ses messages sont gardés ; seule sa clé de relève est remplacée.
     */
    private Optional<Ids> repeated(UUID boxId, CreateRequest request) {
        Optional<QueueStore.Queue> existing = Optional.ofNullable(request.sendId()).flatMap(store::bySendId)
                .filter(queue -> queue.boxId().equals(boxId));
        existing.ifPresent(queue -> store.updateKey(queue.sendId(), request.queueKey()));
        return existing.map(queue -> new Ids(queue.sendId(), queue.recvId()));
    }

    /**
     * Identifiant de dépôt réservé par la box avant son enrôlement : admis seulement s'il est celui d'une adresse
     * publiée dans son entrée d'annuaire signée (aucune autre box ne peut se l'approprier).
     */
    private void requireReserved(UUID boxId, String sendId) {
        if (!ID.matcher(sendId).matches()) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Identifiant de dépôt invalide");
        }
        if (!reserved.published(boxId, sendId)) {
            throw new RelayException(HttpStatus.CONFLICT,
                    "Identifiant de dépôt absent de l'entrée d'annuaire de la box");
        }
    }

    /** File désignée par son identifiant de dépôt ; 404 sinon. */
    public QueueStore.Queue bySendId(String sendId) {
        return store.bySendId(sendId).orElseThrow(() -> new RelayException(HttpStatus.NOT_FOUND, "File inconnue"));
    }

    /** File désignée par son identifiant de relève ; 404 sinon. */
    public QueueStore.Queue byRecvId(String recvId) {
        return store.byRecvId(recvId).orElseThrow(() -> new RelayException(HttpStatus.NOT_FOUND, "File inconnue"));
    }

    public Deposited deposit(QueueStore.Queue queue, UUID senderBox, byte[] envelope) {
        if (envelope.length == 0 || envelope.length > MAX_ENVELOPE) {
            throw new RelayException(HttpStatus.CONTENT_TOO_LARGE, "Message vide ou trop long");
        }
        if (store.pending(queue.recvId()) >= MAX_PENDING) {
            throw new RelayException(HttpStatus.INSUFFICIENT_STORAGE, "File pleine : la box destinataire ne relève plus");
        }
        if (store.pendingFrom(queue.recvId(), senderBox) >= MAX_PENDING_PER_SENDER) {
            throw new RelayException(HttpStatus.TOO_MANY_REQUESTS,
                    "Trop de messages en attente de cette box pour ce destinataire");
        }
        Instant now = clock.instant();
        String messageId = OpaqueIds.message();
        store.deposit(queue.recvId(), messageId, senderBox, envelope, now, now.plus(properties.defaultTtl()));
        return new Deposited(messageId);
    }

    /** Messages en attente ; attend au plus {@code wait} (plafonné) s'il n'y en a aucun. */
    public List<Delivered> receive(QueueStore.Queue queue, Duration wait) throws InterruptedException, IOException {
        return polling.await(wait, () -> Optional.of(store.messages(queue.recvId(), clock.instant(), BATCH))
                .filter(messages -> !messages.isEmpty())).orElse(List.of()).stream()
                .map(m -> new Delivered(m.messageId(), m.receivedAt(), Codec.base64Url(m.content()))).toList();
    }

    public void ack(QueueStore.Queue queue, String messageId) {
        if (!store.delete(queue.recvId(), messageId)) {
            throw new RelayException(HttpStatus.NOT_FOUND, "Message inconnu");
        }
    }

    public Ids rotate(QueueStore.Queue queue) {
        Ids ids = new Ids(OpaqueIds.capability(), OpaqueIds.capability());
        if (!store.rotate(queue, ids.recvId(), ids.sendId())) {
            throw new RelayException(HttpStatus.NOT_FOUND, "File inconnue");
        }
        return ids;
    }

    public int purge() {
        int purged = store.purge(clock.instant());
        if (purged > 0) {
            LOG.log(Level.INFO, "{0} message(s) expiré(s) supprimé(s)", purged);
        }
        return purged;
    }
}
