package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.Codec;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.message.IuMailbox;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.message.QueueAddress;
import com.imagunity.transport.iu.message.ReceiveQueue;
import com.imagunity.transport.iu.relay.Backoff;
import com.imagunity.transport.iu.relay.CapabilityKeys;
import com.imagunity.transport.iu.relay.RelayRefusedException;
import com.imagunity.transport.iu.relay.Retry;
import com.imagunity.transport.iu.relay.Threads;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Files de réception de la box, une par relais : leur création, leurs adresses à publier dans l'annuaire et leur relève
 * en continu ({@link IuMailbox}).
 */
final class ReceiveQueues implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ReceiveQueues.class.getName());

    private final List<URI> relays;
    private final IuStore store;
    private final IuMsgClient messages;
    private final UUID boxId;
    private final HybridKeyPair identity;
    private final Retry retry;
    private final Function<ReceiveQueue, IuMailbox> opener;
    private final Map<URI, ReentrantLock> queueLocks = new ConcurrentHashMap<>();
    private final List<IuMailbox> mailboxes = new CopyOnWriteArrayList<>();
    private final List<Thread> starters = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    /**
     * @param relays relais de l'organisation, le principal d'abord
     * @param opener boîte de réception d'une file, prête à être relevée
     */
    ReceiveQueues(List<URI> relays, IuStore store, IuMsgClient messages, UUID boxId, HybridKeyPair identity,
                  Retry retry, Function<ReceiveQueue, IuMailbox> opener) {
        this.relays = relays;
        this.store = store;
        this.messages = messages;
        this.boxId = boxId;
        this.identity = identity;
        this.retry = retry;
        this.opener = opener;
    }

    /** Relève chaque file en continu ; créée au besoin, avec de nouveaux essais tant que son relais est injoignable. */
    void start() {
        for (URI relay : relays) {
            starters.add(Thread.ofVirtual().name("iu-démarrage").start(() -> startMailbox(relay)));
        }
    }

    /** Adresses par clé d'annuaire : {@code iu} pour le relais principal, puis {@code iu-2}, {@code iu-3}… */
    Map<String, String> addresses() {
        Map<String, String> addresses = new LinkedHashMap<>();
        for (int i = 0; i < relays.size(); i++) {
            addresses.put(i == 0 ? QueueAddress.DIRECTORY_KEY : QueueAddress.DIRECTORY_KEY + "-" + (i + 1),
                    address(relays.get(i)));
        }
        return addresses;
    }

    private void startMailbox(URI relay) {
        Backoff backoff = new Backoff(Backoff.MAX);
        while (!closed) {
            try {
                IuMailbox box = opener.apply(queue(relay, true));
                if (closed) {
                    return;
                }
                mailboxes.add(box);
                box.start(retry.sleeper());
                LOG.log(Level.INFO, "Relève de la file IU-T sur {0}", relay);
                return;
            } catch (RuntimeException e) {
                // TransportException, mais aussi réponse illisible du relais (JSON invalide derrière un proxy) ou
                // erreur du registre local : sans nouvel essai, la file de ce relais ne serait plus relevée avant le
                // redémarrage de la box.
                LOG.log(Level.WARNING, "File IU-T sur {0} indisponible, nouvel essai : {1}", relay, e.getMessage());
                try {
                    retry.sleeper().sleep(backoff.next());
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    /**
     * File de réception de cette box : créée sur le relais au premier appel, puis relue.
     *
     * <p>Elle est créée avec l'identifiant de dépôt réservé par la box ({@link #address}), que son entrée
     * d'annuaire publie. Si le relais le refuse parce que l'entrée en publie un autre, ou aucun (box enrôlée avant de
     * passer à IU-T), la file est créée avec un identifiant tiré par le relais : la demande d'enrôlement suivante porte
     * alors cette adresse, à faire signer par le responsable.
     *
     * @param patient réessayer longuement sur coupure ; sinon un seul essai
     */
    private ReceiveQueue queue(URI relay, boolean patient) {
        // Un verrou par relais : un relais injoignable au démarrage ne retient pas la création des autres files.
        ReentrantLock lock = queueLock(relay);
        lock.lock();
        try {
            return queueLocked(relay, patient);
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock queueLock(URI relay) {
        return queueLocks.computeIfAbsent(relay, r -> new ReentrantLock());
    }

    private ReceiveQueue queueLocked(URI relay, boolean patient) {
        Optional<ReceiveQueue> existing = store.queue(relay);
        if (existing.isPresent()) {
            return existing.get();
        }
        ReceiveQueue created;
        try {
            created = createQueue(relay, patient, reservedSendId(relay));
        } catch (RelayRefusedException e) {
            if (e.status() != 409) {
                throw e;
            }
            LOG.log(Level.WARNING, "Adresse réservée non publiée dans l''entrée de la box ({0}) : file créée avec un "
                    + "identifiant tiré par le relais, entrée à faire réémettre", e.getMessage());
            created = createQueue(relay, patient, null);
        }
        store.saveQueue(created);
        LOG.log(Level.INFO, "File de réception IU-T créée : {0}", created.address());
        return created;
    }

    private ReceiveQueue createQueue(URI relay, boolean patient, String sendId) {
        // Tirée une fois pour toutes les tentatives : une création dont la réponse s'est perdue est retrouvée.
        KeyPair key = CapabilityKeys.generate();
        Retry.Call<ReceiveQueue> create = () -> IuMailbox.create(messages, relay, boxId, identity, sendId, key);
        if (patient) {
            return retry.run("Création de la file de réception", create);
        }
        try {
            return create.call();
        } catch (IOException e) {
            throw new TransportException("Relais injoignable : " + e.getMessage(), e);
        }
    }

    private synchronized String reservedSendId(URI relay) {
        return store.reservedSendId(relay, relay.equals(relays.getFirst())).orElseGet(() -> {
            byte[] id = new byte[32];
            new SecureRandom().nextBytes(id);
            String sendId = Codec.base64Url(id);
            store.saveReservedSendId(relay, sendId);
            return sendId;
        });
    }

    /**
     * Adresse de la file sur ce relais. Si la file ne peut pas encore être créée (box pas encore enrôlée, relais
     * injoignable), l'adresse qu'elle aura : celle de l'identifiant de dépôt réservé, que le relais n'attribuera qu'à
     * cette box une fois son entrée publiée.
     */
    String address(URI relay) {
        // File en cours de création (relais injoignable : nouvelles tentatives pendant plusieurs minutes) : l'adresse
        // réservée, sans attendre. La demande d'enrôlement ne reste pas bloquée derrière un relais absent.
        ReentrantLock lock = queueLock(relay);
        if (!lock.tryLock()) {
            return store.queue(relay).map(q -> q.address().toString())
                    .orElseGet(() -> new QueueAddress(relay, reservedSendId(relay)).toString());
        }
        try {
            return queueLocked(relay, false).address().toString();
        } catch (TransportException e) {
            LOG.log(Level.INFO, "File IU-T sur {0} pas encore créée ({1}) : adresse réservée publiée", relay,
                    e.getMessage());
            return new QueueAddress(relay, reservedSendId(relay)).toString();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        Threads.stop(starters, Threads.STOP_WAIT); // avant les relèves : plus aucune ne s'ajoute ensuite
        mailboxes.forEach(IuMailbox::close);
    }
}
