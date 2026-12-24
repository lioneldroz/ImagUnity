package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.TransportPort;
import com.imagunity.transport.iu.message.IuMailbox;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.message.QueueAddress;
import com.imagunity.transport.iu.relay.RelayUrl;
import com.imagunity.transport.iu.relay.Retry;
import com.imagunity.transport.iu.relay.Threads;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Transport IU-T (spécification {@code docs/reference/specification-protocole.md}, § 13.2) : adaptateur du
 * {@link TransportPort} sur les relais IU-FILE + IU-MSG de l'organisation. Cette classe assemble les rôles du transport
 * et répond au port ; chaque rôle a sa classe.
 *
 * <ul>
 *   <li><b>Appairage par l'annuaire</b> : l'adresse de la file de chaque box est publiée dans son entrée signée. La
 *       console appaire une box de l'annuaire ({@link #connect} avec cette adresse) ; en face, le premier
 *       message signé d'une box active de l'annuaire crée le contact ({@link TransportEvent.PeerConnected}). Ni lien
 *       d'invitation, ni demande de contact à accepter.</li>
 *   <li><b>Messages</b> : signés par la box, chiffrés pour le destinataire, enregistrés dans une boîte d'envoi puis
 *       déposés dans sa file ({@link IuOutbox}) ; la file de cette box est relevée en continu
 *       ({@link ReceiveQueues}), et ses messages remis à l'orchestrateur ({@link Inbox}).</li>
 *   <li><b>Fichiers</b> : découpés et téléversés sur les relais ({@link OutgoingFiles}) ; la description (clés de
 *       retrait des morceaux) part ensuite par messages, en plusieurs fragments si elle dépasse la taille d'un
 *       message. Le destinataire télécharge, vérifie et réassemble ({@link IncomingFiles}).</li>
 *   <li><b>Reprise</b> : l'état de chaque envoi et réception est enregistré à chaque morceau ({@link IuStore}) ;
 *       au démarrage ({@link #start()}), les transferts interrompus reprennent où ils en étaient.</li>
 * </ul>
 * Les morceaux ne sont téléchargés que depuis les relais admis (ceux de l'organisation, ou d'une organisation
 * partenaire reconnue) : une description qui n'en désigne aucun est écartée.
 */
public final class IuTransport implements TransportPort {

    private static final System.Logger LOG = System.getLogger(IuTransport.class.getName());

    static final String CONTACT = "iu.contact";
    static final String TEXT = "iu.text";
    static final String FILE = "iu.file";
    /** Intervalle entre deux nettoyages de l'état des transferts terminés. */
    static final Duration CLEANUP_EVERY = Duration.ofHours(1);
    /** Ce que l'orchestrateur n'a pas pu traiter (message, offre, fin de transfert) est remis à cet intervalle. */
    static final Duration REDELIVER_EVERY = Duration.ofMinutes(1);

    /**
     * Réglages.
     *
     * @param relays    relais de l'organisation, le principal d'abord : une file de réception sur chacun, et une copie
     *                  des morceaux de chaque envoi sur chacun (redondance : un relais peut disparaître sans perte)
     * @param stateDir  dossier de l'état durable (file, contacts, transferts en cours)
     * @param ttl       durée de séjour demandée pour les morceaux
     * @param parallel  transferts de fichiers simultanés
     * @param keepState durée de conservation de l'état d'un transfert terminé, et d'un message jamais déposé
     * @param early     annonce anticipée (§ 6.6) : la description part dès la création des morceaux, et le
     *                  destinataire télécharge au fil du téléversement
     * @param chunkSize taille de morceau imposée, ou 0 pour l'adapter à la liaison ({@link IuLink})
     * @param replicas  copies des morceaux de chaque envoi, sur autant de relais (0 : un par relais)
     */
    public record Settings(List<URI> relays, Path stateDir, Duration ttl, int parallel, Duration keepState,
                           boolean early, int chunkSize, int replicas) {

        public Settings {
            if (relays == null || relays.isEmpty()) {
                throw new IllegalArgumentException("Au moins un relais IU-T");
            }
            relays = relays.stream().map(RelayUrl::normalize).distinct().toList();
            if (replicas < 0) {
                throw new IllegalArgumentException("Nombre de copies négatif : " + replicas);
            }
            if (parallel < 1) {
                throw new IllegalArgumentException("Au moins un transfert à la fois");
            }
            if (chunkSize != 0 && !ChunkLayout.SIZES.contains(chunkSize)) {
                throw new IllegalArgumentException("Taille de morceau non admise : " + chunkSize
                        + " (256 Kio, 1, 4 ou 8 Mio)");
            }
        }

        /** Un seul relais. */
        public Settings(URI relay, Path stateDir, Duration ttl, int parallel, Duration keepState, boolean early,
                        int chunkSize) {
            this(List.of(relay), stateDir, ttl, parallel, keepState, early, chunkSize, 0);
        }

        /** Relais principal. */
        public URI relay() {
            return relays.getFirst();
        }

        /** Copies des morceaux : sur combien de relais. */
        int copies() {
            return replicas == 0 ? relays.size() : Math.min(replicas, relays.size());
        }

        /** Un seul relais, annonce anticipée, taille de morceau adaptée à la liaison. */
        public Settings(URI relay, Path stateDir, Duration ttl, int parallel, Duration keepState) {
            this(relay, stateDir, ttl, parallel, keepState, true, 0);
        }
    }

    private final Settings settings;
    private final UUID boxId;
    private final IuDirectory directory;
    private final Clock clock;
    private final IuStore store;
    private final OutgoingFiles outgoing;
    private final FileEvents fileEvents;
    private final IncomingFiles incoming;
    private final Inbox inbox;
    private final MessageSealer sealer;
    private final IuOutbox outbox;
    private final ReceiveQueues queues;
    private final Listeners listeners = new Listeners();
    private final Transfers transfers = new Transfers();
    private final List<Thread> background = new CopyOnWriteArrayList<>();
    private volatile boolean started;
    private volatile boolean closed;
    private Duration cleanupEvery = CLEANUP_EVERY;
    private Duration redeliverEvery = REDELIVER_EVERY;
    private Duration lostChunksEvery = Duration.ofMinutes(1);

    public IuTransport(Settings settings, UUID boxId, HybridKeyPair identity, HybridKemKeyPair keys,
                       IuDirectory directory, HttpClient http, Clock clock, Retry retry) {
        this.settings = settings;
        this.boxId = boxId;
        this.directory = directory;
        this.clock = clock;
        this.store = new IuStore(settings.stateDir());
        IuMsgClient messages = new IuMsgClient(http, clock);
        this.sealer = new MessageSealer(boxId, identity, directory, clock);
        this.outbox = new IuOutbox(store, messages, boxId, identity, this::addressesOf, clock,
                settings.keepState(), id -> !directory.partnerRelays(id).isEmpty());
        this.fileEvents = new FileEvents(listeners, clock);
        this.outgoing = new OutgoingFiles(settings, store, sealer, outbox, transfers, listeners, fileEvents,
                boxId, identity, http, clock, retry);
        this.incoming = new IncomingFiles(settings, store, directory, transfers, listeners, fileEvents,
                http, clock, retry);
        this.inbox = new Inbox(boxId, store, directory, incoming, listeners, clock);
        this.queues = new ReceiveQueues(settings.relays(), store, messages, boxId, identity, retry,
                queue -> new IuMailbox(messages, queue, keys, boxId,
                        id -> directory.partner(id).map(IuDirectory.Partner::signingKey), inbox::onMessage, clock));
    }

    /**
     * Démarre le transport : boîte d'envoi, relève de la file (créée au besoin, réessayée tant que le relais est
     * injoignable), reprise des transferts interrompus. À appeler une fois tous les écouteurs abonnés.
     */
    @Override
    public synchronized void start() {
        if (started || closed) {
            return;
        }
        started = true;
        forgetOld();
        background.add(repeat("iu-nettoyage", cleanupEvery, this::forgetOld));
        inbox.redeliver(false); // messages acquittés, mais pas encore traités à l'arrêt de la box
        background.add(repeat("iu-remise", redeliverEvery, () -> {
            inbox.redeliver(true);
            incoming.offerAgain();
            fileEvents.emitAgain();
        }));
        background.add(repeat("iu-perdus", lostChunksEvery, outgoing.lostChunks()::check));
        outbox.start();
        outgoing.resume();
        incoming.resume();
        // En dernier : un fichier accepté dès les premiers messages ne doit pas être pris aussi pour une reprise.
        queues.start();
    }

    // --- Appairage ---

    @Override
    public String addressKind() {
        return QueueAddress.DIRECTORY_KEY;
    }

    /**
     * Adresse de la file de réception de cette box, à publier dans sa demande d'enrôlement. Si la file ne peut pas
     * encore être créée (box pas encore enrôlée, relais injoignable), l'adresse qu'elle aura : celle de l'identifiant
     * de dépôt réservé, que le relais n'attribuera qu'à cette box une fois son entrée publiée.
     */
    @Override
    public String contactAddress() {
        return queues.address(settings.relay());
    }

    /**
     * Adresses des files de réception de cette box, une par relais, à publier dans sa demande d'enrôlement : {@code iu}
     * pour le relais principal, puis {@code iu-2}, {@code iu-3}…
     */
    @Override
    public Map<String, String> contactAddresses() {
        return queues.addresses();
    }

    @Override
    public Optional<UUID> authenticatedBox(PeerId peer) {
        return store.contact(peer.value()).map(IuStore.Contact::boxId);
    }

    /**
     * Appaire la box de l'annuaire qui publie cette adresse : le contact est créé et annoncé à la box distante, qui le
     * crée à son tour à la réception.
     */
    @Override
    public void connect(String contactAddress) {
        String address;
        try {
            address = QueueAddress.parse(contactAddress).toString();
        } catch (TransportException e) {
            throw new TransportException("Adresse IU-T invalide : " + contactAddress, e);
        }
        IuDirectory.Partner partner = directory.byAddress(address)
                .orElseThrow(() -> new TransportException("Aucune box de l'annuaire ne publie l'adresse " + address));
        if (partner.boxId().equals(boxId)) {
            throw new TransportException("Adresse de cette box");
        }
        byte[] envelope = sealer.seal(partner.boxId(), CONTACT, "");
        boolean[] created = new boolean[1];
        IuStore.Contact contact = store.addContact(partner.boxId(), created);
        outbox.enqueue(partner.boxId(), envelope);
        listeners.emit(new TransportEvent.PeerConnected(new PeerId(contact.peerId()), partner.displayName()));
    }

    // --- Messages ---

    @Override
    public void sendMessage(PeerId peer, String text) {
        UUID to = store.boxOf(peer);
        outbox.enqueue(to, sealer.seal(to, TEXT, text));
    }

    /** Adresses des files d'une box active de l'annuaire, une par relais (vide : inconnue ou inactive). */
    private List<QueueAddress> addressesOf(UUID box) {
        return directory.partner(box).filter(IuDirectory.Partner::active).map(IuDirectory.Partner::addresses)
                .orElse(List.of()).stream().map(QueueAddress::parse).toList();
    }

    // --- Fichiers ---

    @Override
    public long sendFile(PeerId peer, Path file) {
        return outgoing.send(peer, file);
    }

    @Override
    public void discardSentFile(long fileId) {
        outgoing.discard(fileId);
    }

    @Override
    public void receiveFile(long fileId, Path target) {
        incoming.receive(fileId, target);
    }

    // --- Événements ---

    @Override
    public void addListener(Consumer<TransportEvent> listener) {
        listeners.add(listener);
    }

    @Override
    public void subscribe(Function<TransportEvent, CompletableFuture<Void>> listener) {
        listeners.subscribe(listener);
    }

    /**
     * Rejoue ce que l'orchestrateur a pu manquer pendant un arrêt de la box : fichiers proposés mais pas encore
     * acceptés, fichiers reçus ou envoyés. Les écouteurs sont idempotents.
     */
    @Override
    public void catchUp() {
        int replayed = incoming.catchUp() + outgoing.catchUp();
        LOG.log(Level.INFO, "Rattrapage IU-T : {0} événement(s) rejoué(s)", replayed);
    }

    // --- Fils et nettoyage ---

    /** Répète une tâche de fond jusqu'à la fermeture ; un échec est journalisé, la tâche est reprise au tour suivant. */
    private Thread repeat(String name, Duration every, Runnable task) {
        return Thread.ofVirtual().name(name).start(() -> {
            while (!closed) {
                try {
                    Thread.sleep(every);
                    task.run();
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Tâche de fond " + name + " en échec, reprise au tour suivant", e);
                }
            }
        });
    }

    /**
     * Oublie l'état des transferts terminés ou échoués depuis longtemps (morceaux expirés sur le relais), au démarrage
     * puis toutes les {@link #CLEANUP_EVERY}. Un transfert en cours n'est jamais oublié.
     */
    private void forgetOld() {
        Instant limit = clock.instant().minus(settings.keepState());
        incoming.forgetBefore(limit);
        outgoing.forgetBefore(limit);
    }

    /** Pour les tests : nettoyages plus rapprochés (avant {@link #start()}). */
    void cleanupEvery(Duration every) {
        this.cleanupEvery = every;
    }

    /** Pour les tests : remises plus rapprochées des messages pas encore traités (avant {@link #start()}). */
    void redeliverEvery(Duration every) {
        this.redeliverEvery = every;
    }

    /** Pour les tests : recherches plus rapprochées des morceaux perdus (avant {@link #start()}). */
    void lostChunksEvery(Duration every) {
        this.lostChunksEvery = every;
        outgoing.lostChunks().every(every);
    }

    /** Pour les tests : envois et réceptions en cours. */
    boolean busy() {
        return transfers.busy();
    }

    IuStore store() {
        return store;
    }

    OutgoingFiles outgoing() {
        return outgoing;
    }

    Inbox inbox() {
        return inbox;
    }

    IuOutbox outbox() {
        return outbox;
    }

    @Override
    public void close() {
        closed = true;
        transfers.closing();
        // Chaque fil est attendu : une fois fermé, le transport n'écrit plus dans son dossier d'état.
        inbox.close();
        outbox.close();
        Threads.stop(background, Threads.STOP_WAIT);
        queues.close();
        transfers.stop();
    }
}
