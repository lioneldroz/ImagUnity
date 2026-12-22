package com.imagunity.transport.iu;

import com.imagunity.protocol.ChunkLayout;
import com.imagunity.protocol.Chunks;
import com.imagunity.protocol.FileDescription;
import com.imagunity.protocol.ProtocolException;
import com.imagunity.transport.TransportException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;

/**
 * Téléchargement d'un paquet décrit par une {@link FileDescription} : chaque morceau est téléchargé (avec reprise),
 * vérifié, écrit à sa place, puis acquitté auprès du relais ; le paquet réassemblé est vérifié en entier.
 */
public final class IuFileDownloader {

    /** Attente longue demandée au relais pour un morceau pas encore téléversé. */
    static final Duration WAIT = Duration.ofSeconds(30);
    private static final System.Logger LOG = System.getLogger(IuFileDownloader.class.getName());

    private final HttpClient http;
    private final Clock clock;
    private final Retry retry;
    /** Partagé par les réceptions menées en parallèle : table sûre en accès concurrent. */
    private final Map<String, IuFileClient> clients = new java.util.concurrent.ConcurrentHashMap<>();
    /** Relais en échec récent : essayés en dernier. */
    private final Map<String, java.time.Instant> failing = new java.util.concurrent.ConcurrentHashMap<>();
    static final Duration FAILING_FOR = Duration.ofMinutes(1);

    public IuFileDownloader(HttpClient http, Clock clock, Retry retry) {
        this.http = http;
        this.clock = clock;
        this.retry = retry;
    }

    /**
     * Tour de passage d'un téléchargement, quand leur nombre est limité : rendu pendant qu'un morceau se fait attendre,
     * repris avant de demander le morceau suivant.
     */
    interface Turn {

        /** Sans limite. */
        Turn ALWAYS = new Turn() {
            @Override
            public void acquire() {
            }

            @Override
            public void release() {
            }
        };

        void acquire() throws InterruptedException;

        void release();
    }

    /** Comme {@link #download(FileDescription, Path, Set, IntConsumer, LongConsumer, Turn)}, sans limite de nombre. */
    public void download(FileDescription description, Path target, Set<Integer> done, IntConsumer onChunk,
                         LongConsumer progress) throws IOException {
        download(description, target, done, onChunk, progress, Turn.ALWAYS);
    }

    /**
     * Télécharge le paquet dans {@code target}.
     *
     * @param done      morceaux déjà écrits dans {@code target} (reprise), à ne pas retélécharger
     * @param onChunk   reçoit le rang de chaque morceau écrit et acquitté (à enregistrer pour reprendre)
     * @param progress  reçoit le nombre d'octets utiles reçus
     * @param turn      tour de passage, rendu tant qu'aucune réplique ne fournit le morceau demandé
     * @throws TransportException si un morceau ne peut pas être obtenu, ou si le paquet réassemblé est altéré
     */
    void download(FileDescription description, Path target, Set<Integer> done, IntConsumer onChunk,
                  LongConsumer progress, Turn turn) throws IOException {
        ChunkLayout layout = description.layout();
        long received = done.stream().mapToLong(layout::payload).sum();
        for (FileDescription.Chunk chunk : description.chunks()) {
            if (done.contains(chunk.index())) {
                continue;
            }
            try {
                turn.acquire(); // rendu si le morceau précédent s'est fait attendre
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException("Téléchargement du morceau " + chunk.index() + " interrompu", e);
            }
            Fetched fetched = fetch(description, layout, chunk, target, turn);
            IuFileClient client = fetched.client();
            FileDescription.Replica replica = fetched.replica();
            // Le morceau est noté reçu avant d'être acquitté : un acquittement ne se reprend pas (le relais oublie le
            // morceau), et un arrêt brutal entre les deux ferait sinon redemander au relais un morceau qu'il n'a plus.
            onChunk.accept(chunk.index());
            // Au mieux, un seul essai : l'acquittement ne fait que libérer le relais plus tôt (l'émetteur retire ses
            // copies à la fin du transfert, et elles expirent). Un relais tombé juste après avoir servi le morceau ne
            // doit pas bloquer la réception.
            try {
                client.ack(replica.recipientId(), replica.privateRetrievalKey());
            } catch (IOException | RelayRefusedException e) {
                LOG.log(System.Logger.Level.INFO, "Acquittement du morceau {0} sur {1} impossible : {2}",
                        chunk.index(), replica.relay(), Retry.reason(e));
            }
            received += layout.payload(chunk.index());
            progress.accept(received);
        }
        if (Files.size(target) != layout.size() || !sha256(target).equals(description.digest())) {
            throw new TransportException("Paquet " + description.fileName()
                    + " réassemblé différent de la description (taille ou empreinte)");
        }
    }

    private record Fetched(IuFileClient client, FileDescription.Replica replica) {
    }

    /**
     * Obtient un morceau et l'écrit à sa place, en basculant d'une réplique à l'autre : chaque tour essaie une fois
     * chaque réplique encore valable, dans l'ordre de la description ; une réplique refusée définitivement (retirée,
     * expirée) ou altérée est écartée. Entre deux tours, attente croissante comme {@link Retry}, jusqu'à sa patience.
     * Avec une seule réplique, le comportement est celui de {@link Retry#run}.
     */
    private Fetched fetch(FileDescription description, ChunkLayout layout, FileDescription.Chunk chunk, Path target,
                          Turn turn) throws IOException {
        java.util.List<FileDescription.Replica> replicas = new java.util.ArrayList<>(chunk.replicas());
        java.time.Instant now = clock.instant();
        // Stable : l'ordre de la description est gardé, les relais en échec récent passent après les autres.
        replicas.sort(java.util.Comparator.comparing(r -> failing.getOrDefault(r.relay(), java.time.Instant.MIN)
                .isAfter(now)));
        Duration waited = Duration.ZERO;
        // Temps réel écoulé (attentes longues comprises) : la patience ne se prolonge pas indéfiniment, et rien n'est
        // attendu au-delà de l'expiration annoncée des morceaux.
        java.time.Instant giveUp = clock.instant().plus(retry.patience());
        if (description.expiresAt().isBefore(giveUp)) {
            giveUp = description.expiresAt();
        }
        Duration delay = Duration.ofSeconds(1);
        RuntimeException refused = null;
        Exception failure = null;
        while (true) {
            for (java.util.Iterator<FileDescription.Replica> it = replicas.iterator(); it.hasNext(); ) {
                FileDescription.Replica replica = it.next();
                IuFileClient client = clients.computeIfAbsent(replica.relay(),
                        relay -> new IuFileClient(URI.create(relay), http, clock));
                byte[] content;
                try {
                    content = client.download(replica.recipientId(), replica.privateRetrievalKey(),
                            layout.chunkSize(), WAIT);
                } catch (IOException e) {
                    failure = e;
                    failing.put(replica.relay(), clock.instant().plus(FAILING_FOR));
                    continue;
                } catch (RelayRefusedException e) {
                    if (e.retryable()) {
                        failure = e;
                        if (e.status() != 425) {
                            failing.put(replica.relay(), clock.instant().plus(FAILING_FOR));
                        }
                    } else {
                        refused = e;
                        it.remove();
                    }
                    continue;
                }
                try {
                    Chunks.write(target, layout, chunk.index(), content, chunk.digest());
                    failing.remove(replica.relay());
                    return new Fetched(client, replica);
                } catch (ProtocolException e) {
                    refused = new TransportException("Paquet " + description.fileName() + " : " + e.getMessage(), e);
                    it.remove();
                }
            }
            if (replicas.isEmpty()) {
                throw refused;
            }
            if (waited.compareTo(retry.patience()) >= 0 || !clock.instant().isBefore(giveUp)) {
                throw new TransportException("Téléchargement du morceau " + chunk.index() + " impossible : "
                        + (failure == null ? "aucune réplique" : Retry.reason(failure)), failure);
            }
            // Morceau pas encore téléversé (émetteur arrêté, peut-être pour des heures) ou relais injoignable : les
            // autres réceptions passent. L'attente continue sans place ; un seul morceau peut alors arriver en plus.
            turn.release();
            try {
                retry.sleeper().sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException("Téléchargement du morceau " + chunk.index() + " interrompu", e);
            }
            waited = waited.plus(delay);
            delay = delay.multipliedBy(2).compareTo(retry.maxDelay()) > 0 ? retry.maxDelay() : delay.multipliedBy(2);
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
