package com.imagunity.orchestration;

import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.packaging.PackageReader;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Orchestrateur côté destinataire : reçoit les paquets d'un partenaire, les vérifie et restitue
 * l'étude au PACS local.
 *
 * <pre>
 * fichier proposé ──téléchargement──► fichier reçu ─┐
 * annonce reçue ────────────────────────────────────┴─► tous les paquets là ? ──► vérification ──► restitution
 * </pre>
 * Les fichiers et l'annonce arrivent dans n'importe quel ordre : la restitution est tentée à chaque arrivée.
 * Une fois le transfert restitué ou en échec, un {@link TransferAck accusé} part vers l'émetteur ; s'il n'a pas pu
 * partir, il est renvoyé plus tard ({@link #sendPendingAcks}).
 *
 * <p>Relance par l'émetteur : une nouvelle annonce d'un transfert en échec (même groupe de paquets) ouvre une
 * nouvelle tentative ; les paquets de la tentative ratée ont été écartés à l'échec. Une nouvelle annonce d'un
 * transfert déjà restitué ne déclenche qu'un nouvel accusé, et ses paquets ne sont pas retéléchargés.
 * Une nouvelle annonce reçue pendant la réception remplace la précédente, sans perdre les paquets déjà restitués.
 * Une annonce déjà reçue (même date d'émission, remise par le transport) ne fait que reprendre ce qui restait à faire.
 *
 * <p>Ce qui vient d'un partenaire n'est pas fiable :
 * <ul>
 *   <li>seuls les partenaires appairés et admis par l'annuaire sont écoutés ; si le refus peut se lever, l'annonce ou
 *       le fichier est rendu au transport, qui le remettra ;</li>
 *   <li>un fichier n'est téléchargé que si son nom suit le format des paquets et si sa taille est bornée ;</li>
 *   <li>une annonce mal formée est ignorée ;</li>
 *   <li>chaque paquet doit avoir la taille et l'empreinte SHA-256 annoncées ; chiffré pour cette box
 *       ({@link PacketEncryption}), il doit se déchiffrer ; il doit ensuite passer les contrôles du
 *       {@link PackageReader}, et son manifeste correspondre à l'annonce ;</li>
 *   <li>le {@link StudyRestorer} valide chaque instance avant de l'envoyer au PACS.</li>
 * </ul>
 *
 * <p>Il traite les annonces et les accusés ; {@link InboundPackets} suit les fichiers téléchargés,
 * {@link PacketRestorer} vérifie un paquet et le restitue.
 *
 * <p>Toutes les étapes s'exécutent sur l'{@link Executor} fourni, prévu à un seul fil.
 */
public final class ReceiveOrchestrator {

    private static final System.Logger LOG = System.getLogger(ReceiveOrchestrator.class.getName());

    private final InboundRepository inbound;
    private final PeerRepository peers;
    private final TransportPort transport;
    private final Executor executor;
    private final Clock clock;
    private final TransferMessages messages;
    private final PeerAuthorization authorization;
    private final InboundPackets packets;
    private final PacketRestorer restorer;
    /** Transferts dont l'accusé attend, déjà signalés dans le journal. */
    private final Set<UUID> delayedAcks = new HashSet<>();

    public ReceiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                               PackageReader reader, StudyRestorer restorer, Path inboxDir, long maxFileSize,
                               Executor executor, Clock clock, PeerSecurity security) {
        this.inbound = inbound;
        this.peers = peers;
        this.transport = transport;
        this.executor = executor;
        this.clock = clock;
        this.messages = new TransferMessages(security.signer());
        this.authorization = security.authorization();
        this.packets = new InboundPackets(inbound, transport, inboxDir, maxFileSize, clock, messages,
                this::tryComplete, this::fail);
        this.restorer = new PacketRestorer(peers, reader, restorer, security.encryption(), inboxDir, clock);
    }

    /** S'abonne aux événements du transport, reprend les transferts annoncés et les accusés en attente. */
    public void start() {
        // Fin du traitement rendue au transport : un message qui n'a pas pu être traité sera remis de nouveau.
        transport.subscribe(event -> CompletableFuture.runAsync(() -> onTransportEvent(event), executor));
        run(this::recover);
    }

    /**
     * Envoie les accusés qui n'ont pas pu partir (annuaire pas à jour, disque plein…) ; à appeler de temps en temps.
     * Sans eux, l'émetteur attendrait jusqu'au redémarrage de cette box.
     */
    public void sendPendingAcks() {
        run(() -> inbound.findAwaitingAck().forEach(t -> recover(t, () -> sendAck(t))));
    }

    private void run(Runnable step) {
        executor.execute(() -> {
            try {
                step.run();
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, "Étape de réception en échec", e);
            }
        });
    }

    void onTransportEvent(TransportEvent event) {
        switch (event) {
            case TransportEvent.FileOffered offered -> onFileOffered(offered);
            case TransportEvent.FileReceived received -> packets.onReceived(received);
            case TransportEvent.FileFailed failed -> packets.onFailed(failed);
            case TransportEvent.MessageReceived message -> {
                onMessage(message);
                if (TransferMessages.looksLikeAnnouncement(message.text())) {
                    inbound.sync(); // le transport oublie l'annonce dès la fin de ce traitement
                }
            }
            default -> {
                // connexion, progression, fin d'envoi : sans objet pour la réception
            }
        }
    }

    private void onFileOffered(TransportEvent.FileOffered offered) {
        Optional<Peer> peer = peers.findByTransportPeerId(offered.peer().value());
        if (peer.isEmpty()) {
            LOG.log(Level.WARNING, "Fichier proposé par un contact non appairé : ignoré");
            return;
        }
        if (!refused(peer.get())) {
            packets.onOffered(peer.get(), offered);
        }
    }

    // --- Annonces ---

    private void onMessage(TransportEvent.MessageReceived message) {
        Optional<Peer> peer = peers.findByTransportPeerId(message.peer().value());
        if (!TransferMessages.looksLikeAnnouncement(message.text())) {
            return;
        }
        if (peer.isEmpty()) {
            LOG.log(Level.WARNING, "Annonce d'un contact non appairé : ignorée");
            return;
        }
        // Avant la signature, qui ne peut pas être vérifiée tant que le partenaire n'est pas lié à sa box.
        if (refused(peer.get())) {
            return;
        }
        Optional<TransferAnnouncement> announcement = messages.receiveAnnouncement(peer.get(), message.text());
        if (announcement.isEmpty()) {
            return;
        }
        TransferAnnouncement a = announcement.get();
        Optional<String> invalid = a.problem();
        if (invalid.isPresent()) {
            LOG.log(Level.WARNING, "Annonce de {0} invalide ({1}) : ignorée", peer.get().name(), invalid.get());
            return;
        }
        Optional<InboundTransfer> existing = inbound.findTransfer(peer.get().name(), a.transferId());
        Instant createdAt = clock.instant();
        if (existing.isPresent()) {
            InboundTransfer known = existing.get();
            if (isReplay(known, a)) {
                // Même annonce, remise après un redémarrage ou une erreur : ce qui restait à faire reprend.
                tryComplete(peer.get().name(), known.packageGroupId());
                return;
            }
            if (known.state() == InboundTransfer.State.RESTORED) {
                sendAck(known); // l'émetteur n'a pas eu l'accusé : il relance, on le lui renvoie
                return;
            }
            if (known.state() == InboundTransfer.State.ANNOUNCED && continues(known, a)) {
                // Relancé pendant la réception : l'accusé devra répondre à cette annonce, et non à la précédente.
                inbound.saveTransfer(known.announcedAgain(messages.store(a), clock.instant()));
                LOG.log(Level.INFO, "Transfert {0} relancé par {1} pendant sa réception", a.transferId(),
                        peer.get().name());
                tryComplete(peer.get().name(), a.packageGroupId());
                return;
            }
            if (known.state() != InboundTransfer.State.FAILED || !known.packageGroupId().equals(a.packageGroupId())) {
                return; // annonce en double, ou relance incohérente
            }
            // Relance d'un transfert en échec : le nouvel enregistrement repart sans paquet restitué, l'étude
            // entière est donc restituée de nouveau au PACS.
            createdAt = known.createdAt();
            LOG.log(Level.INFO, "Transfert {0} relancé par {1}", a.transferId(), peer.get().name());
        }
        inbound.saveTransfer(InboundTransfer.announced(a.transferId(), peer.get().name(), a.packageGroupId(),
                a.studyInstanceUid(), a.parts().size(), messages.store(a), createdAt, clock.instant()));
        LOG.log(Level.INFO, "Transfert {0} annoncé par {1} ({2} paquet(s))", a.transferId(), peer.get().name(),
                a.parts().size());
        tryComplete(peer.get().name(), a.packageGroupId());
    }

    /** Vrai si l'annonce reçue est celle déjà enregistrée (même date d'émission, ou sans date des deux côtés). */
    private boolean isReplay(InboundTransfer known, TransferAnnouncement received) {
        return messages.decodeAnnouncement(known.announcement())
                .map(stored -> Objects.equals(stored.announcedAt(), received.announcedAt()))
                .orElse(false);
    }

    /** Vrai si l'annonce reçue porte sur les mêmes paquets que celle enregistrée, et lui est postérieure. */
    private boolean continues(InboundTransfer known, TransferAnnouncement received) {
        return known.packageGroupId().equals(received.packageGroupId())
                && known.partCount() == received.parts().size() && received.announcedAt() != null
                && messages.decodeAnnouncement(known.announcement()).map(TransferAnnouncement::announcedAt)
                        .map(stored -> stored.isBefore(received.announcedAt())).orElse(true);
    }

    // --- Restitution ---

    /**
     * Restitue au fil de l'eau : chaque paquet reçu (et annoncé) est vérifié et restitué au PACS sans attendre les
     * autres ; les séries prioritaires, dans les premiers paquets, arrivent ainsi les premières. Une fois tous les
     * paquets restitués, le nombre d'instances est contrôlé et l'accusé part.
     */
    private void tryComplete(String peerName, String groupId) {
        Optional<InboundTransfer> found = inbound.findTransferByGroup(peerName, groupId)
                .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED);
        if (found.isEmpty()) {
            return;
        }
        InboundTransfer transfer = found.get();
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        List<TransferAnnouncement.Part> parts = a.parts().stream()
                .sorted(Comparator.comparingInt(TransferAnnouncement.Part::index)).toList();
        for (TransferAnnouncement.Part part : parts) {
            if (transfer.restoredParts().contains(part.index())) {
                // Copie restée sur le disque si la box s'est arrêtée juste après la restitution du paquet.
                packets.discardRestored(peerName, part.fileName());
                continue;
            }
            Optional<InboundFile> file = inbound.findFiles(peerName, part.fileName()).stream()
                    .filter(f -> f.state() == InboundFile.State.DOWNLOADED).findFirst();
            if (file.isEmpty()) {
                continue; // pas encore reçu : restitué à son arrivée
            }
            Optional<InboundTransfer> progressed = restorePart(transfer, a, part, file.get());
            if (progressed.isEmpty()) {
                return; // échec : transfert en échec, accusé envoyé
            }
            transfer = progressed.get();
        }
        if (transfer.restoredParts().size() < parts.size()) {
            return; // en attente d'autres paquets
        }
        if (transfer.restoredInstances() != transfer.expectedInstances()) {
            fail(transfer, "Étude incomplète : " + transfer.restoredInstances() + " instance(s) sur "
                    + transfer.expectedInstances());
            return;
        }
        InboundTransfer restored = transfer.restored(clock.instant());
        inbound.saveTransfer(restored);
        LOG.log(Level.INFO, "Transfert {0} de {1} restitué au PACS local ({2} instance(s))", transfer.transferId(),
                transfer.peerName(), restored.restoredInstances());
        sendAck(restored);
    }

    /** Restitue un paquet et enregistre l'avancement ; rend le transfert mis à jour, vide en cas d'échec. */
    private Optional<InboundTransfer> restorePart(InboundTransfer transfer, TransferAnnouncement a,
                                                  TransferAnnouncement.Part part, InboundFile file) {
        InboundTransfer progressed;
        try {
            progressed = restorer.restore(transfer, a, part, file.file());
        } catch (IOException | RuntimeException e) {
            fail(transfer, "Restitution impossible : " + e.getMessage());
            return Optional.empty();
        }
        inbound.saveTransfer(progressed);
        packets.discardRestored(transfer.peerName(), part.fileName());
        LOG.log(Level.INFO, "Transfert {0} de {1} : paquet {2}/{3} restitué au PACS local ({4} instance(s), {5}/{3} "
                + "paquet(s))", transfer.transferId(), transfer.peerName(), part.index(), part.count(),
                progressed.restoredInstances() - transfer.restoredInstances(), progressed.restoredParts().size());
        return Optional.of(progressed);
    }

    void recover() {
        List<InboundTransfer> announced = inbound.findTransfers(InboundTransfer.State.ANNOUNCED);
        if (!announced.isEmpty()) {
            LOG.log(Level.INFO, "Reprise : {0} transfert(s) reçu(s) en attente", announced.size());
        }
        announced.forEach(t -> recover(t, () -> tryComplete(t.peerName(), t.packageGroupId())));
        List<InboundTransfer> awaitingAck = inbound.findAwaitingAck();
        if (!awaitingAck.isEmpty()) {
            LOG.log(Level.INFO, "Reprise : {0} accusé(s) à envoyer", awaitingAck.size());
        }
        awaitingAck.forEach(t -> recover(t, () -> sendAck(t)));
    }

    /** Reprend un transfert ; une erreur (annonce enregistrée illisible, par exemple) n'arrête pas les suivants. */
    private static void recover(InboundTransfer transfer, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Transfert " + transfer.transferId() + " de " + transfer.peerName()
                    + " : reprise impossible", e);
        }
    }

    // --- Accusé ---

    /** Envoie l'accusé d'un transfert terminé ; s'il ne peut pas partir, voir {@link #sendPendingAcks}. */
    private void sendAck(InboundTransfer transfer) {
        Optional<Peer> peer = peers.findByName(transfer.peerName());
        if (peer.isEmpty()) {
            LOG.log(delayed(transfer), "Accusé du transfert {0} non envoyé : partenaire {1} inconnu",
                    transfer.transferId(), transfer.peerName());
            return;
        }
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        boolean restored = transfer.state() == InboundTransfer.State.RESTORED;
        TransferAck ack = new TransferAck(transfer.transferId(), transfer.packageGroupId(),
                restored ? TransferAck.Result.RESTORED : TransferAck.Result.FAILED, transfer.restoredInstances(),
                TransferMessages.partsDigest(a.packageGroupId(), a.parts()),
                restored ? null : Reasons.truncate(transfer.errorMessage()), a.announcedAt());
        try {
            transport.sendMessage(new PeerId(peer.get().transportPeerId()), messages.encode(ack));
        } catch (RuntimeException e) { // quelle que soit la panne : la reprise des autres transferts doit continuer
            LOG.log(delayed(transfer), "Accusé du transfert {0} non envoyé, nouvel essai plus tard : {1}",
                    transfer.transferId(), e.getMessage());
            return;
        }
        inbound.saveTransfer(transfer.acknowledged(clock.instant()));
        delayedAcks.remove(transfer.transferId());
        LOG.log(Level.INFO, "Accusé {0} du transfert {1} envoyé à {2}", ack.result(), transfer.transferId(),
                transfer.peerName());
    }

    /** Niveau de journal d'un accusé qui ne part pas : averti une fois, puis en détail seulement. */
    private Level delayed(InboundTransfer transfer) {
        return delayedAcks.add(transfer.transferId()) ? Level.WARNING : Level.DEBUG;
    }

    // --- Outils ---

    /**
     * Vrai (et journalisé) si l'annuaire interdit de recevoir de ce partenaire.
     *
     * @throws RefusedForNowException si ce refus peut se lever : le transport remettra l'événement plus tard
     */
    private boolean refused(Peer peer) {
        Optional<String> refusal = authorization.refusal(peer);
        if (refusal.isEmpty()) {
            return false;
        }
        if (authorization.refusalMayLift(peer)) {
            throw new RefusedForNowException(refusal.get());
        }
        LOG.log(Level.WARNING, "Réception refusée : {0}", refusal.get());
        return true;
    }

    private void fail(InboundTransfer transfer, String reason) {
        InboundTransfer failed = transfer.failed(reason, clock.instant());
        inbound.saveTransfer(failed);
        LOG.log(Level.WARNING, "Transfert {0} de {1} en échec : {2}", transfer.transferId(), transfer.peerName(),
                reason);
        packets.discardAll(failed);
        sendAck(failed);
    }
}
