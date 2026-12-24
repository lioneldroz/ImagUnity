package com.imagunity.transport.iu.file;

import com.imagunity.directory.Digests;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Suite;
import com.imagunity.domain.storage.FileDigests;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.protocol.Chunks;
import com.imagunity.protocol.Codec;
import com.imagunity.protocol.FileDescription;
import com.imagunity.protocol.OpaqueIds;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.relay.CapabilityKeys;
import com.imagunity.transport.iu.relay.RelayRefusedException;
import com.imagunity.transport.iu.relay.Retry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.ObjIntConsumer;

/**
 * Envoi d'un paquet par IU-FILE (spécification § 5, 6) : découpage et empreintes, création de tous les morceaux, puis
 * téléversement. L'état ({@link UploadState}) est rendu à chaque morceau terminé pour être enregistré : après une
 * coupure ou un redémarrage, l'envoi reprend aux morceaux non téléversés.
 */
public final class IuFileUploader {

    private static final System.Logger LOG = System.getLogger(IuFileUploader.class.getName());

    private final IuFileClient client;
    private final UUID boxId;
    private final HybridKeyPair identity;
    private final Clock clock;
    private final Retry retry;
    private final SecureRandom random = new SecureRandom();

    public IuFileUploader(IuFileClient client, UUID boxId, HybridKeyPair identity, Clock clock, Retry retry) {
        this.client = client;
        this.boxId = boxId;
        this.identity = identity;
        this.clock = clock;
        this.retry = retry;
    }

    /**
     * État d'un envoi, à enregistrer pour reprendre.
     *
     * @param transferId 16 octets aléatoires, base64url
     * @param fileName   nom du paquet
     * @param relay      relais
     * @param chunkSize  taille des morceaux
     * @param size       taille du paquet
     * @param digest     SHA-256 du paquet
     * @param expiresAt  expiration sur le relais
     * @param chunks     morceaux
     * @param paddingKey clé de remplissage du dernier morceau (base64url), ou {@code null} pour des zéros (envoi
     *                   préparé avant la v0.5)
     */
    public record UploadState(String transferId, String fileName, String relay, int chunkSize, long size,
                              String digest, Instant expiresAt, List<ChunkState> chunks, String paddingKey) {

        public UploadState {
            chunks = List.copyOf(chunks);
        }

        public UploadState(String transferId, String fileName, String relay, int chunkSize, long size, String digest,
                           Instant expiresAt, List<ChunkState> chunks) {
            this(transferId, fileName, relay, chunkSize, size, digest, expiresAt, chunks, null);
        }

        byte[] padding() {
            return paddingKey == null ? null : Codec.fromBase64Url(paddingKey, "clé de remplissage");
        }

        public boolean complete() {
            return chunks.stream().allMatch(ChunkState::uploaded);
        }

        ChunkLayout layout() {
            return new ChunkLayout(size, chunkSize, chunks.size());
        }

        /** Octets utiles déjà téléversés. */
        public long uploadedBytes() {
            ChunkLayout layout = layout();
            return chunks.stream().filter(ChunkState::uploaded).mapToLong(c -> layout.payload(c.index())).sum();
        }

        /** Avec ces morceaux notés téléversés. */
        public UploadState withUploaded(Set<Integer> indexes) {
            return new UploadState(transferId, fileName, relay, chunkSize, size, digest, expiresAt,
                    chunks.stream().map(c -> indexes.contains(c.index()) ? c.uploadedNow() : c).toList(), paddingKey);
        }

        /** Avec ces morceaux de nouveau à téléverser : le relais les a perdus. */
        public UploadState withLost(Set<Integer> indexes) {
            return new UploadState(transferId, fileName, relay, chunkSize, size, digest, expiresAt,
                    chunks.stream().map(c -> indexes.contains(c.index()) ? c.with(false) : c).toList(), paddingKey);
        }

        UploadState with(ChunkState chunk) {
            List<ChunkState> updated = new ArrayList<>(chunks);
            updated.set(chunk.index(), chunk);
            return new UploadState(transferId, fileName, relay, chunkSize, size, digest, expiresAt, updated,
                    paddingKey);
        }

        /** Sans les clés : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "UploadState[transferId=" + transferId + ", fileName=" + fileName + ", relay=" + relay
                    + ", size=" + size + ", chunks=" + chunks + ", paddingKey=***]";
        }

        public String toJson() {
            return Codec.json().writeValueAsString(this);
        }

        public static UploadState fromJson(String json) {
            return Codec.json().readValue(json, UploadState.class);
        }
    }

    /**
     * Un morceau de l'envoi.
     *
     * @param index        rang
     * @param digest       empreinte du morceau complété
     * @param senderId     identifiant de l'émetteur sur le relais
     * @param senderKey    clé privée de l'émetteur (PKCS#8, base64url)
     * @param recipientId  identifiant de retrait
     * @param retrievalKey clé privée de retrait (PKCS#8, base64url), transmise au destinataire dans la description
     * @param uploaded     vrai une fois téléversé
     */
    public record ChunkState(int index, String digest, String senderId, String senderKey, String recipientId,
                             String retrievalKey, boolean uploaded) {

        /** Sans les clés privées : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "ChunkState[index=" + index + ", senderId=" + senderId + ", recipientId=" + recipientId
                    + ", uploaded=" + uploaded + ", clés=***]";
        }

        ChunkState uploadedNow() {
            return with(true);
        }

        private ChunkState with(boolean uploaded) {
            return new ChunkState(index, digest, senderId, senderKey, recipientId, retrievalKey, uploaded);
        }
    }

    /** Découpe le paquet et crée tous ses morceaux sur le relais (requêtes légères, sans données). */
    public UploadState prepare(Path packet, int chunkSize, Duration ttl) throws IOException {
        ChunkLayout layout = ChunkLayout.of(Files.size(packet), chunkSize);
        byte[] padding = new byte[Chunks.PADDING_KEY];
        random.nextBytes(padding);
        // Paquet lu en entier avant de créer quoi que ce soit : illisible, il ne laisse pas de morceau sur le relais.
        List<String> digests = Chunks.digests(packet, layout, padding);
        String packetDigest = FileDigests.sha256(packet);
        List<ChunkState> chunks = createChunks(digests, chunkSize, ttl);
        return new UploadState(OpaqueIds.id(), packet.getFileName().toString(), client.relay().toString(),
                chunkSize, layout.size(), packetDigest, clock.instant().plus(ttl),
                chunks, Codec.base64Url(padding));
    }

    /**
     * Crée sur le relais de cet envoyeur une copie des morceaux d'un envoi déjà préparé sur un autre relais : mêmes
     * morceaux (même découpage, même remplissage, mêmes empreintes), autres identifiants et clés. Le paquet n'est pas
     * relu.
     */
    public UploadState prepareCopy(UploadState of) {
        Duration ttl = Duration.between(clock.instant(), of.expiresAt());
        if (ttl.isNegative() || ttl.isZero()) {
            throw new TransportException("Envoi expiré, copie impossible");
        }
        List<ChunkState> chunks = createChunks(of.chunks().stream().map(ChunkState::digest).toList(), of.chunkSize(),
                ttl);
        return new UploadState(of.transferId(), of.fileName(), client.relay().toString(), of.chunkSize(), of.size(),
                of.digest(), of.expiresAt(), chunks, of.paddingKey());
    }

    /**
     * Crée les morceaux sur le relais, un par empreinte, chacun avec ses propres clés. Interrompue (relais injoignable
     * en cours de route), la création supprime ceux déjà créés : plus personne ne les connaît, et ils occuperaient le
     * quota de la box jusqu'à leur expiration.
     */
    private List<ChunkState> createChunks(List<String> digests, int chunkSize, Duration ttl) {
        List<ChunkState> chunks = new ArrayList<>();
        try {
            for (String digest : digests) {
                int index = chunks.size();
                KeyPair sender = CapabilityKeys.generate();
                KeyPair recipient = CapabilityKeys.generate();
                IuFileClient.Created created = retry.run("Création du morceau " + index, () -> client.create(boxId,
                        identity, chunkSize, digest, sender.getPublic(), List.of(recipient.getPublic()), ttl));
                chunks.add(new ChunkState(index, digest, created.senderId(), CapabilityKeys.encode(sender.getPrivate()),
                        created.recipientIds().getFirst(), CapabilityKeys.encode(recipient.getPrivate()), false));
            }
        } catch (RuntimeException e) {
            delete(chunks);
            throw e;
        }
        return chunks;
    }

    /**
     * Téléverse les morceaux qui ne l'ont pas encore été.
     *
     * @param checkpoint reçoit l'état après chaque morceau téléversé (à enregistrer)
     * @param progress   reçoit le nombre d'octets téléversés depuis le début de l'envoi
     */
    public UploadState upload(Path packet, UploadState state, Consumer<UploadState> checkpoint,
                              LongConsumer progress) throws IOException {
        return uploadChunks(packet, state, (current, index) -> checkpoint.accept(current), progress);
    }

    /** Comme {@link #upload} ; {@code checkpoint} reçoit aussi le rang du morceau qui vient d'être téléversé. */
    public UploadState uploadChunks(Path packet, UploadState state, ObjIntConsumer<UploadState> checkpoint,
                                    LongConsumer progress) throws IOException {
        ChunkLayout layout = state.layout();
        if (Files.size(packet) != state.size()) {
            throw new TransportException("Paquet modifié depuis la préparation de l'envoi : " + packet);
        }
        UploadState current = state;
        long done = state.uploadedBytes();
        for (ChunkState chunk : state.chunks()) {
            if (chunk.uploaded()) {
                continue;
            }
            byte[] content = Chunks.read(packet, layout, chunk.index(), state.padding());
            if (!Digests.hex(content).equals(chunk.digest())) {
                throw new TransportException("Paquet modifié depuis la préparation de l'envoi : " + packet);
            }
            PrivateKey key = CapabilityKeys.decode(chunk.senderKey());
            retry.run("Téléversement du morceau " + chunk.index(), () -> {
                client.upload(chunk.senderId(), key, content);
                return null;
            });
            current = current.with(chunk.uploadedNow());
            checkpoint.accept(current, chunk.index());
            done += layout.payload(chunk.index());
            progress.accept(done);
        }
        return current;
    }

    /**
     * Description à transmettre au destinataire, dans un message chiffré et signé.
     *
     * @param copies l'envoi sur chacun de ses relais, le principal d'abord : chaque morceau a une réplique par copie,
     *               dans cet ordre (le destinataire essaie la première, puis bascule sur les suivantes)
     * @param early  annoncée dès la création des morceaux, avant la fin de leur téléversement (§ 6.6)
     */
    public static FileDescription description(List<UploadState> copies, boolean early) {
        UploadState first = copies.getFirst();
        List<FileDescription.Chunk> chunks = new ArrayList<>();
        for (int i = 0; i < first.chunks().size(); i++) {
            List<FileDescription.Replica> replicas = new ArrayList<>();
            for (UploadState copy : copies) {
                ChunkState c = copy.chunks().get(i);
                replicas.add(new FileDescription.Replica(copy.relay(), c.recipientId(), c.retrievalKey()));
            }
            chunks.add(new FileDescription.Chunk(i, first.chunks().get(i).digest(), replicas));
        }
        return new FileDescription(Suite.ID, first.transferId(), early ? FileDescription.EARLY : FileDescription.COMPLETE,
                first.fileName(), first.chunkSize(), first.chunks().size(), first.size(), first.digest(), chunks,
                first.expiresAt());
    }

    /**
     * Ce qu'un relais garde d'un envoi terminé.
     *
     * @param awaited morceaux que le destinataire n'a pas encore retirés
     * @param lost    rang de ceux, parmi eux, dont le relais a perdu le contenu
     */
    public record Remaining(int awaited, Set<Integer> lost) {
    }

    /**
     * Demande au relais l'état de chaque morceau de l'envoi, sans nouvel essai. Un morceau qu'il ne connaît plus a été
     * retiré par le destinataire, ou a expiré.
     */
    public Remaining remaining(UploadState state) throws IOException {
        int awaited = 0;
        Set<Integer> lost = new TreeSet<>();
        for (ChunkState chunk : state.chunks()) {
            IuFileClient.State held;
            try {
                held = client.state(chunk.senderId(), CapabilityKeys.decode(chunk.senderKey()));
            } catch (RelayRefusedException e) {
                if (e.status() == 404) {
                    continue;
                }
                throw e;
            }
            if (held.recipientsAcked() < held.recipients()) {
                awaited++;
                if (!held.uploaded()) {
                    lost.add(chunk.index());
                }
            }
        }
        return new Remaining(awaited, lost);
    }

    /** Retire du relais tous les morceaux de l'envoi (après l'accusé du destinataire, ou abandon). */
    public void delete(UploadState state) {
        delete(state.chunks());
    }

    private void delete(List<ChunkState> chunks) {
        for (ChunkState chunk : chunks) {
            try {
                client.delete(chunk.senderId(), CapabilityKeys.decode(chunk.senderKey()));
            } catch (IOException | RuntimeException e) {
                // Au mieux : déjà supprimé (acquitté par le destinataire, ou expiré), ou il expirera.
                LOG.log(System.Logger.Level.DEBUG, "Morceau non supprimé : {0}", Retry.reason(e));
            }
        }
    }
}
