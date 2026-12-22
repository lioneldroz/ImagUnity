package com.imagunity.relay.chunks;

import com.imagunity.directory.Suite;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.relay.RelayProperties;
import com.imagunity.relay.access.CapabilityKeys;
import com.imagunity.relay.common.LongPoll;
import com.imagunity.relay.common.OpaqueIds;
import com.imagunity.relay.common.RelayException;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;

/**
 * Règles d'IU-FILE (spécification § 6.2) : création, téléversement vérifié, retrait par capacité, acquittement,
 * suppression, expiration, quotas.
 */
public final class ChunkService {

    private static final System.Logger LOG = System.getLogger(ChunkService.class.getName());
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    static final int MAX_RECIPIENTS = 16;
    /** Secondes avant de redemander un morceau pas encore téléversé. */
    private static final long RETRY_DOWNLOAD = 2;

    /**
     * Création demandée par une box.
     *
     * @param suite         {@code IU1}
     * @param size          taille du morceau (une taille admise)
     * @param digest        empreinte SHA-256 attendue
     * @param senderKey     clé publique Ed25519 de l'émetteur (X.509, base64url)
     * @param recipientKeys clés publiques de retrait, une par destinataire
     * @param ttl           durée de séjour demandée, en secondes (facultative)
     */
    public record CreateRequest(String suite, int size, String digest, String senderKey, List<String> recipientKeys,
                                Long ttl) {
    }

    /** Identifiants attribués. */
    public record Created(String senderId, List<String> recipientIds) {
    }

    /** État vu par l'émetteur, sans identifier les destinataires. */
    public record State(boolean uploaded, int recipientsAcked, int recipients) {
    }

    private final ChunkStore store;
    private final ChunkContents contents;
    private final RelayProperties properties;
    private final Clock clock;
    private final LongPoll polling;
    /** Une création à la fois : deux demandes simultanées ne prennent pas la même place. */
    private final Object creation = new Object();

    public ChunkService(ChunkStore store, ChunkContents contents, RelayProperties properties, Clock clock) {
        this.store = store;
        this.contents = contents;
        this.properties = properties;
        this.clock = clock;
        this.polling = new LongPoll(clock, properties.maxWait());
    }

    public Created create(UUID boxId, CreateRequest request) throws IOException {
        if (!Suite.ID.equals(request.suite())) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Suite non prise en charge : " + request.suite());
        }
        if (!ChunkLayout.SIZES.contains(request.size())) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Taille de morceau non admise : " + request.size());
        }
        if (request.digest() == null || !SHA256.matcher(request.digest()).matches()) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Empreinte invalide");
        }
        CapabilityKeys.decode(request.senderKey());
        List<String> keys = request.recipientKeys() == null ? List.of() : request.recipientKeys();
        if (keys.isEmpty() || keys.size() > MAX_RECIPIENTS) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Entre 1 et " + MAX_RECIPIENTS + " destinataires");
        }
        keys.forEach(CapabilityKeys::decode);
        Duration ttl = request.ttl() == null || request.ttl() <= 0 ? properties.defaultTtl()
                : Duration.ofSeconds(request.ttl());
        if (ttl.compareTo(properties.maxTtl()) > 0) {
            ttl = properties.maxTtl();
        }
        Instant now = clock.instant();
        String senderId = OpaqueIds.capability();
        List<ChunkStore.Recipient> recipients = new ArrayList<>();
        for (String key : keys) {
            recipients.add(new ChunkStore.Recipient(OpaqueIds.capability(), senderId, key, false));
        }
        ChunkStore.Chunk chunk = new ChunkStore.Chunk(senderId, boxId, request.senderKey(), request.size(),
                request.digest(), false, now, now.plus(ttl));
        synchronized (creation) {
            requireRoom(chunk);
            store.create(chunk, recipients);
        }
        return new Created(senderId, recipients.stream().map(ChunkStore.Recipient::recipientId).toList());
    }

    /**
     * Place pour ce morceau, dans le volume permis à la box et sur le disque. Les morceaux annoncés et pas encore reçus
     * comptent : une box annonce tous ceux d'un examen avant de les envoyer.
     */
    private void requireRoom(ChunkStore.Chunk chunk) throws IOException {
        if (store.bytesOf(chunk.boxId()) + chunk.size() > properties.quotaPerBox().toBytes()) {
            throw new RelayException(HttpStatus.INSUFFICIENT_STORAGE, "Volume maximal déposé par cette box atteint");
        }
        OptionalLong free = contents.usableSpace();
        if (free.isPresent() && free.getAsLong() - store.awaitedBytes() - chunk.size()
                < properties.minFreeSpace().toBytes()) {
            throw new RelayException(HttpStatus.INSUFFICIENT_STORAGE, "Espace disque du relais insuffisant");
        }
    }

    /** Morceau d'un émetteur ; 404 sinon. */
    public ChunkStore.Chunk chunk(String senderId) {
        return store.chunk(senderId).filter(c -> c.expiresAt().isAfter(clock.instant()))
                .orElseThrow(() -> new RelayException(HttpStatus.NOT_FOUND, "Morceau inconnu ou expiré"));
    }

    /** Destinataire non acquitté d'un morceau non expiré ; 404 sinon (sans dire pourquoi). */
    public ChunkStore.Recipient recipient(String recipientId) {
        ChunkStore.Recipient recipient = store.recipient(recipientId).filter(r -> !r.acked())
                .orElseThrow(() -> new RelayException(HttpStatus.NOT_FOUND, "Morceau inconnu ou expiré"));
        chunk(recipient.senderId());
        return recipient;
    }

    /** Met en place un téléversement reçu, s'il a la taille et l'empreinte annoncées. */
    public void upload(ChunkStore.Chunk chunk, IncomingChunks.Received received) throws IOException {
        try {
            if (received.size() != chunk.size() || !received.sha256().equals(chunk.digest())) {
                throw new RelayException(HttpStatus.BAD_REQUEST,
                        "Morceau différent de celui annoncé (taille ou empreinte)");
            }
            if (stored(chunk)) {
                return; // déjà reçu : renvoi après une réponse perdue
            }
            contents.commit(received, chunk.senderId());
            if (!store.markUploaded(chunk.senderId())) {
                // Morceau supprimé (par l'émetteur ou la purge) pendant le téléversement : rien ne doit rester.
                contents.delete(chunk.senderId());
                throw new RelayException(HttpStatus.NOT_FOUND, "Morceau inconnu ou expiré");
            }
        } finally {
            Files.deleteIfExists(received.temp());
        }
    }

    /**
     * Contenu d'un morceau, en attendant au plus {@code wait} s'il n'est pas encore téléversé.
     *
     * @throws RelayException 425 si le morceau n'est toujours pas téléversé, ou si son contenu est perdu : l'émetteur
     *                        peut le renvoyer, ou un stockage momentanément absent le retrouver
     */
    public Resource download(ChunkStore.Recipient recipient, Duration wait) throws InterruptedException, IOException {
        ChunkStore.Chunk chunk = polling.await(wait, () -> Optional.of(chunk(recipient.senderId()))
                .filter(ChunkStore.Chunk::uploaded)).orElseThrow(ChunkService::notUploaded);
        if (!stored(chunk)) {
            LOG.log(Level.WARNING, "Contenu d'un morceau reçu absent ou tronqué sur le stockage");
            throw notUploaded();
        }
        return contents.open(chunk.senderId(), chunk.size());
    }

    private static RelayException notUploaded() {
        return new RelayException(HttpStatus.TOO_EARLY, "Morceau pas encore téléversé", RETRY_DOWNLOAD);
    }

    /** Vrai si le morceau a été reçu et que le stockage le détient toujours. */
    private boolean stored(ChunkStore.Chunk chunk) throws IOException {
        return chunk.uploaded() && contents.holds(chunk.senderId(), chunk.size());
    }

    /**
     * Acquitte un retrait ; le morceau est supprimé quand tous ses destinataires l'ont acquitté, par la prochaine purge
     * si le stockage refuse.
     */
    public void ack(ChunkStore.Recipient recipient) {
        store.ack(recipient.recipientId());
        if (store.recipients(recipient.senderId()).stream().allMatch(ChunkStore.Recipient::acked)) {
            deleted(recipient.senderId());
        }
    }

    public State state(ChunkStore.Chunk chunk) throws IOException {
        List<ChunkStore.Recipient> recipients = store.recipients(chunk.senderId());
        return new State(stored(chunk), (int) recipients.stream().filter(ChunkStore.Recipient::acked).count(),
                recipients.size());
    }

    public void delete(String senderId) throws IOException {
        // Contenu d'abord : si le stockage refuse, la ligne reste et la purge réessaiera (pas d'objet orphelin).
        contents.delete(senderId);
        store.delete(senderId);
        // Puis encore une fois : un téléversement mis en place entre les deux (après la première suppression, avant
        // celle de la ligne) aurait laissé un contenu sans ligne, que ni la purge ni le quota ne verraient. Un
        // téléversement mis en place plus tard trouve la ligne supprimée et retire son contenu lui-même.
        try {
            contents.delete(senderId);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Contenu du morceau supprimé non retiré : {0}", e.getMessage());
        }
    }

    /** Supprime si possible ; sinon la prochaine purge réessaiera. */
    private boolean deleted(String senderId) {
        try {
            delete(senderId);
            return true;
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Morceau à supprimer gardé jusqu''à la prochaine purge : {0}", e.getMessage());
            return false;
        }
    }

    /**
     * Supprime les morceaux expirés, ceux créés mais jamais téléversés à temps, et ceux que tous ont acquittés.
     *
     * @return morceaux réellement supprimés
     */
    public int purge() {
        Instant now = clock.instant();
        int purged = (int) store.purgeable(now, now.minus(properties.incompleteTtl())).stream().filter(this::deleted)
                .count();
        if (purged > 0) {
            LOG.log(Level.INFO, "{0} morceau(x) supprimé(s) par la purge", purged);
        }
        return purged;
    }
}
