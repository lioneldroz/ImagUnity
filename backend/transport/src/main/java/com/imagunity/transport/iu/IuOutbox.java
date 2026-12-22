package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.Codec;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.message.QueueAddress;
import com.imagunity.transport.iu.relay.Backoff;
import com.imagunity.transport.iu.relay.RelayRefusedException;
import com.imagunity.transport.iu.relay.Retry;
import com.imagunity.transport.iu.relay.Threads;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Boîte d'envoi IU-MSG : les messages scellés sont enregistrés, puis déposés en arrière-plan dans la file du
 * destinataire. Comme une poste restante côté émetteur, un relais injoignable ne bloque pas l'orchestrateur : le dépôt
 * est réessayé jusqu'au succès, ou jusqu'à {@code maxAge}.
 *
 * <ul>
 *   <li>ordre de dépôt conservé pour chaque destinataire ; un destinataire injoignable ne retarde pas les autres ;</li>
 *   <li>le destinataire a une file par relais : le message est déposé dans chacune (un exemplaire par adresse), et le
 *       destinataire ne le traite qu'une fois ; un relais injoignable ne retarde ni le dépôt sur les autres, ni
 *       celui des messages suivants pour d'autres files ;</li>
 *   <li>l'adresse de la file est relue dans l'annuaire à chaque essai (file renouvelée, entrée réémise) ;</li>
 *   <li>refus définitif du relais (message mal formé ou trop long) : message abandonné et journalisé. Les refus « box
 *       absente ou inactive de l'annuaire du relais » sont réessayés : le relais peut ne pas avoir encore vu une
 *       entrée récente.</li>
 * </ul>
 */
final class IuOutbox implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(IuOutbox.class.getName());

    private final IuStore store;
    private final IuMsgClient client;
    private final UUID boxId;
    private final HybridKeyPair identity;
    private final Function<UUID, List<QueueAddress>> addressesOf;
    private final Clock clock;
    private final Predicate<UUID> partnerBox;
    /** Dernier avertissement « accord à sens unique » par box : au plus un par heure. */
    private final Map<UUID, Instant> oneWayWarned = new ConcurrentHashMap<>();
    private final Duration maxAge;
    private final Semaphore signal = new Semaphore(0);
    /** Dépôts en cours, par suite (box, rang de la file). */
    private final Map<String, CompletableFuture<Void>> deposits = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile Thread sender;
    private volatile boolean running;

    IuOutbox(IuStore store, IuMsgClient client, UUID boxId, HybridKeyPair identity,
             Function<UUID, List<QueueAddress>> addressesOf, Clock clock, Duration maxAge) {
        this(store, client, boxId, identity, addressesOf, clock, maxAge, id -> false);
    }

    /** @param partnerBox vrai pour une box d'une organisation partenaire (fédération) */
    IuOutbox(IuStore store, IuMsgClient client, UUID boxId, HybridKeyPair identity,
             Function<UUID, List<QueueAddress>> addressesOf, Clock clock, Duration maxAge,
             Predicate<UUID> partnerBox) {
        this.partnerBox = partnerBox;
        this.store = store;
        this.client = client;
        this.boxId = boxId;
        this.identity = identity;
        this.addressesOf = addressesOf;
        this.clock = clock;
        this.maxAge = maxAge;
    }

    /** Enregistre un message pour {@code to}, un exemplaire par file du destinataire ; déposé dès que possible. */
    void enqueue(UUID to, byte[] envelope) {
        int slots = Math.max(1, addressesOf.apply(to).size());
        for (int slot = 0; slot < slots; slot++) {
            store.addPending(to, slot, envelope, clock.instant());
        }
        signal.release();
    }

    /**
     * Dépose les messages en attente une fois, et attend la fin des dépôts.
     *
     * @return vrai si tout a été déposé (ou abandonné), faux s'il en reste pour plus tard
     */
    boolean flush() {
        launch().forEach(CompletableFuture::join);
        return store.pending().isEmpty();
    }

    /**
     * Lance le dépôt des messages en attente : une suite par file du destinataire (box, rang de la file), dans l'ordre
     * d'enregistrement, chacune sur son propre fil. Une suite déjà en cours n'est pas relancée : un relais qui ne répond
     * pas n'occupe que la sienne.
     *
     * @return les dépôts en cours ; vide s'il n'y a rien à déposer
     */
    private synchronized Collection<CompletableFuture<Void>> launch() {
        // Suites en cours relevées avant la lecture des messages : une suite qui se termine entre les deux n'est pas
        // relancée sur des messages qu'elle vient de déposer (elle réveille l'envoi, qui relira).
        Map<String, CompletableFuture<Void>> running = new HashMap<>(deposits);
        Map<String, List<IuStore.Pending>> files = new LinkedHashMap<>();
        for (IuStore.Pending pending : store.pending()) {
            files.computeIfAbsent(pending.to() + "#" + pending.slot(), k -> new ArrayList<>()).add(pending);
        }
        files.forEach((key, file) -> {
            if (!running.containsKey(key)) {
                CompletableFuture<Void> deposit = new CompletableFuture<>();
                deposits.put(key, deposit);
                running.put(key, deposit);
                executor.execute(() -> deposit(key, file, deposit));
            }
        });
        return running.values();
    }

    private void deposit(String key, List<IuStore.Pending> file, CompletableFuture<Void> end) {
        boolean done = false;
        try {
            done = flush(file);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Boîte d''envoi IU-T : {0}", Retry.reason(e));
        } finally {
            deposits.remove(key);
            end.complete(null);
            if (done) {
                signal.release(); // des messages ont pu être ajoutés à cette suite entre-temps
            }
        }
    }

    /** Dépose dans l'ordre les messages d'une même file ; s'arrête au premier à réessayer. */
    private boolean flush(List<IuStore.Pending> file) {
        for (IuStore.Pending pending : file) {
            if (pending.createdAt().plus(maxAge).isBefore(clock.instant())) {
                LOG.log(Level.WARNING, "Message pour la box {0} jamais déposé depuis {1} : abandonné", pending.to(),
                        pending.createdAt());
                store.removePending(pending.seq());
                continue;
            }
            List<QueueAddress> addresses = addressesOf.apply(pending.to());
            if (addresses.isEmpty()) {
                LOG.log(Level.WARNING, "Box {0} sans adresse IU-T active dans l''annuaire : message gardé",
                        pending.to());
                return false;
            }
            if (pending.slot() >= addresses.size()) {
                LOG.log(Level.INFO, "Box {0} : file n° {1} retirée de l''entrée, exemplaire abandonné", pending.to(),
                        pending.slot() + 1);
                store.removePending(pending.seq());
                continue;
            }
            QueueAddress address = addresses.get(pending.slot());
            try {
                client.deposit(address, boxId, identity, Codec.fromBase64Url(pending.envelope(), "enveloppe"));
                store.removePending(pending.seq());
            } catch (RelayRefusedException e) {
                if (e.status() == 400 || e.status() == 413) {
                    LOG.log(Level.WARNING, "Message pour la box {0} refusé par le relais, abandonné : {1}",
                            pending.to(), e.getMessage());
                    store.removePending(pending.seq());
                } else {
                    warnOneWay(pending.to(), e);
                    LOG.log(Level.INFO, "Dépôt pour la box {0} à réessayer : {1}", pending.to(), e.getMessage());
                    return false;
                }
            } catch (IOException e) {
                LOG.log(Level.INFO, "Dépôt pour la box {0} à réessayer : {1}", pending.to(), Retry.reason(e));
                return false;
            }
        }
        return true;
    }

    /**
     * Relais d'une organisation partenaire qui ne connaît pas cette box : le plus souvent, le partenaire n'a pas (ou
     * plus) reconnu cette organisation. Signalé clairement, une fois par heure et par box ; le message reste en attente.
     */
    private void warnOneWay(UUID to, RelayRefusedException e) {
        if ((e.status() != 401 && e.status() != 403) || !partnerBox.test(to)) {
            return;
        }
        Instant now = clock.instant();
        Instant last = oneWayWarned.get(to);
        if (last != null && last.plus(Duration.ofHours(1)).isAfter(now)) {
            return;
        }
        oneWayWarned.put(to, now);
        LOG.log(Level.WARNING, "Dépôt refusé par le relais de l''organisation partenaire de la box {0} (HTTP {1}) : "
                + "elle n''a sans doute pas encore reconnu la vôtre (accord à sens unique) ; message gardé", to,
                e.status());
    }

    /** Dépose en continu sur un fil virtuel, jusqu'à {@link #close()}. */
    void start() {
        running = true;
        sender = Thread.ofVirtual().name("iu-envoi").start(() -> {
            Backoff backoff = new Backoff(Backoff.MAX);
            while (running) {
                boolean done;
                try {
                    done = launch().isEmpty();
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Boîte d''envoi IU-T : {0}", e.getMessage());
                    done = false;
                }
                try {
                    if (done) {
                        backoff.reset();
                        signal.tryAcquire(Backoff.MAX.toMillis(), TimeUnit.MILLISECONDS);
                    } else {
                        signal.tryAcquire(backoff.next().toMillis(), TimeUnit.MILLISECONDS);
                    }
                    signal.drainPermits();
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    @Override
    public void close() {
        running = false;
        Thread thread = sender;
        sender = null;
        if (thread != null) {
            Threads.stop(List.of(thread), Threads.STOP_WAIT);
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(Threads.STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
