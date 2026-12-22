package com.imagunity.transport.iu;

import com.imagunity.protocol.SignedMessage;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.iu.message.IuMailbox;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Messages reçus et vérifiés : dédoublonnés, enregistrés, puis remis à l'orchestrateur jusqu'à ce qu'il les ait traités.
 * Pendant que l'annuaire est en retard ou figé, ils sont gardés sans être remis.
 * Les descriptions de fichiers vont à {@link IncomingFiles}.
 */
final class Inbox {

    private static final System.Logger LOG = System.getLogger(Inbox.class.getName());

    /** Message que l'orchestrateur n'a jamais pu traiter : abandonné après ce délai. */
    static final Duration REDELIVER_FOR = Duration.ofDays(1);

    private final UUID boxId;
    private final IuStore store;
    private final IuDirectory directory;
    private final IncomingFiles files;
    private final Listeners listeners;
    private final Clock clock;
    /** Messages en cours de traitement par les écouteurs. */
    private final Set<Long> delivering = ConcurrentHashMap.newKeySet();
    /** Messages déjà remis (même message déposé sur plusieurs relais) : identifiant → réception. */
    private final LinkedHashMap<String, Instant> delivered = new LinkedHashMap<>();
    private boolean deliveredLoaded;
    private volatile boolean closed;

    Inbox(UUID boxId, IuStore store, IuDirectory directory, IncomingFiles files, Listeners listeners, Clock clock) {
        this.boxId = boxId;
        this.store = store;
        this.directory = directory;
        this.files = files;
        this.listeners = listeners;
        this.clock = clock;
    }

    /**
     * Message vérifié d'une file : contact créé au besoin, puis remis à l'orchestrateur. Un même message, déposé dans
     * les files de cette box sur plusieurs relais, n'est remis qu'une fois.
     */
    synchronized void onMessage(SignedMessage message) {
        if (!deliveredLoaded) {
            delivered.putAll(store.seenMessages());
            deliveredLoaded = true;
        }
        forgetDelivered();
        if (delivered.containsKey(message.messageId())) {
            return;
        }
        handle(message);
        delivered.put(message.messageId(), clock.instant());
        // Gardé sur disque : un relais qui redépose un message déjà traité est ignoré, même après un redémarrage.
        store.markSeen(message.messageId(), clock.instant());
    }

    private void forgetDelivered() {
        Instant limit = clock.instant().minus(IuMailbox.SEEN);
        if (delivered.values().removeIf(at -> at.isBefore(limit))) {
            store.forgetSeenBefore(limit);
        }
    }

    private void handle(SignedMessage message) {
        Optional<IuDirectory.Partner> partner = directory.partner(message.boxId());
        Optional<String> rejection = rejection(message.boxId());
        if (rejection.isPresent()) {
            LOG.log(Level.WARNING, "Message {0} de la box {1} écarté : {2}", message.type(), message.boxId(),
                    rejection.get());
            return;
        }
        if (directory.refusalMayLift(boxId, message.boxId())
                && (partner.isEmpty() || store.contactOf(message.boxId()).isEmpty())) {
            LOG.log(Level.WARNING, "Message {0} de la box {1}, sans contact, pendant que l''annuaire est en retard ou "
                    + "figé : écarté", message.type(), message.boxId());
            return;
        }
        boolean[] created = new boolean[1];
        IuStore.Contact contact = store.addContact(message.boxId(), created);
        PeerId peer = new PeerId(contact.peerId());
        if (created[0]) {
            LOG.log(Level.INFO, "Nouveau contact IU-T : « {0} » ({1})", partner.get().displayName(),
                    message.boxId());
            listeners.emit(new TransportEvent.PeerConnected(peer, partner.get().displayName()));
        }
        switch (message.type()) {
            case IuTransport.CONTACT -> {
                // le contact est créé : rien d'autre à faire
            }
            // Enregistré avant d'être acquitté auprès du relais : il ne peut plus se perdre.
            case IuTransport.TEXT -> deliver(store.addReceived(contact.peerId(), message.body(), clock.instant()));
            case IuTransport.FILE -> files.onFragment(contact, message.body());
            default -> LOG.log(Level.WARNING, "Message IU-T de type inconnu {0} : écarté", message.type());
        }
    }

    /**
     * Motif durable d'écarter ce qui vient de cette box ; vide si elle est admise, ou refusée seulement en attendant la
     * prochaine lecture de l'annuaire.
     */
    private Optional<String> rejection(UUID sender) {
        boolean mayLift = directory.refusalMayLift(boxId, sender);
        Optional<IuDirectory.Partner> partner = directory.partner(sender);
        if (partner.isPresent() ? !partner.get().active() : !mayLift) {
            return Optional.of("non active dans l'annuaire");
        }
        return mayLift ? Optional.empty() : directory.refusal(boxId, sender);
    }

    /**
     * Vrai si ce message est à remettre maintenant. Son émetteur est contrôlé à chaque essai : absent de l'annuaire, ou
     * refusé en attendant sa prochaine lecture, le message est gardé ; refusé durablement (révocation, par exemple), il
     * est écarté.
     */
    private boolean admitted(IuStore.Received message) {
        Optional<UUID> contact = store.contact(message.peerId()).map(IuStore.Contact::boxId);
        if (contact.isEmpty()) {
            return true;
        }
        UUID sender = contact.get();
        if (directory.partner(sender).isEmpty() || directory.refusalMayLift(boxId, sender)) {
            return false; // absente au démarrage, par exemple : la prochaine lecture de l'annuaire peut la rendre
        }
        Optional<String> rejection = rejection(sender);
        if (rejection.isPresent()) {
            LOG.log(Level.WARNING, "Message gardé du contact {0} écarté : {1}", new PeerId(message.peerId()),
                    rejection.get());
            store.removeReceived(message.seq());
            return false;
        }
        return true;
    }

    /** Remet un message enregistré aux écouteurs ; oublié une fois que tous l'ont traité, sinon gardé. */
    private void deliver(IuStore.Received message) {
        if (closed || !admitted(message) || !delivering.add(message.seq())) {
            return;
        }
        listeners.emit(new TransportEvent.MessageReceived(new PeerId(message.peerId()), message.text()))
                .whenComplete((done, failure) -> {
                    try {
                        if (failure == null) {
                            store.removeReceived(message.seq());
                        }
                    } finally {
                        delivering.remove(message.seq());
                    }
                });
    }

    /**
     * Remet de nouveau les messages que les écouteurs n'ont pas traités.
     *
     * @param giveUp abandonner les trop anciens ; faux au démarrage, où un message ancien (box longtemps arrêtée) a
     *               encore droit à un essai
     */
    void redeliver(boolean giveUp) {
        Instant limit = clock.instant().minus(REDELIVER_FOR);
        for (IuStore.Received message : store.received()) {
            if (delivering.contains(message.seq())) {
                continue;
            }
            if (giveUp && message.receivedAt().isBefore(limit)) {
                LOG.log(Level.ERROR, "Message du contact {0}, reçu le {1}, jamais traité : abandonné",
                        new PeerId(message.peerId()), message.receivedAt());
                store.removeReceived(message.seq());
                continue;
            }
            deliver(message);
        }
    }

    /** Plus aucun message n'est remis : ceux qui restent le seront au redémarrage. */
    void close() {
        closed = true;
    }
}
