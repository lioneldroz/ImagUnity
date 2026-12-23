package com.imagunity.orchestration;

import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Restitution au fil de l'eau des transferts reçus : chaque paquet reçu (et annoncé) est vérifié et restitué au PACS
 * sans attendre les autres ; les séries prioritaires, dans les premiers paquets, arrivent ainsi les premières. Une fois
 * tous les paquets restitués, le nombre d'instances est contrôlé et l'accusé part.
 *
 * <p>La restitution elle-même se fait sur son propre fil : un PACS lent ou figé ne retient ni les envois, ni les autres
 * réceptions. Tout le reste (états, base) reste sur le fil de l'orchestrateur, qui reçoit le résultat. Un transfert n'a
 * qu'un paquet en restitution à la fois.
 */
final class Restorations {

    private static final System.Logger LOG = System.getLogger(Restorations.class.getName());

    /** Transfert reçu, désigné comme dans la base. */
    private record Key(String peerName, UUID transferId) {

        static Key of(InboundTransfer transfer) {
            return new Key(transfer.peerName(), transfer.transferId());
        }
    }

    /** Paquet confié au fil de restitution. */
    private record Job(InboundTransfer transfer, TransferAnnouncement announcement, TransferAnnouncement.Part part,
                       InboundFile file, UUID origin) {
    }

    private final InboundRepository inbound;
    private final PeerRepository peers;
    private final TransferMessages messages;
    private final InboundPackets packets;
    private final PacketRestorer restorer;
    private final Executor executor;
    private final Executor restoring;
    private final Clock clock;
    private final Consumer<InboundTransfer> completed;
    private final BiConsumer<InboundTransfer, String> failure;
    /** Transferts dont un paquet est en restitution ; lu et modifié sur le fil de l'orchestrateur seulement. */
    private final Set<Key> running = new HashSet<>();

    /**
     * @param executor  fil de l'orchestrateur
     * @param restoring fil des restitutions
     * @param completed transfert entièrement restitué, déjà enregistré
     * @param failure   met en échec un transfert, avec le motif
     */
    Restorations(InboundRepository inbound, PeerRepository peers, TransferMessages messages, InboundPackets packets,
                 PacketRestorer restorer, Executor executor, Executor restoring, Clock clock,
                 Consumer<InboundTransfer> completed, BiConsumer<InboundTransfer, String> failure) {
        this.inbound = inbound;
        this.peers = peers;
        this.messages = messages;
        this.packets = packets;
        this.restorer = restorer;
        this.executor = executor;
        this.restoring = restoring;
        this.clock = clock;
        this.completed = completed;
        this.failure = failure;
    }

    /** Poursuit la restitution du transfert de ce groupe de paquets, s'il est en cours et a un paquet à restituer. */
    void advance(String peerName, String groupId) {
        inbound.findTransferByGroup(peerName, groupId)
                .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .filter(t -> !running.contains(Key.of(t)))
                .ifPresent(this::advance);
    }

    private void advance(InboundTransfer transfer) {
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        List<TransferAnnouncement.Part> parts = a.parts().stream()
                .sorted(Comparator.comparingInt(TransferAnnouncement.Part::index)).toList();
        for (TransferAnnouncement.Part part : parts) {
            if (transfer.restoredParts().contains(part.index())) {
                // Copie restée sur le disque si la box s'est arrêtée juste après la restitution du paquet.
                packets.discardRestored(transfer.peerName(), part.fileName());
                continue;
            }
            Optional<InboundFile> file = inbound.findFiles(transfer.peerName(), part.fileName()).stream()
                    .filter(f -> f.state() == InboundFile.State.DOWNLOADED).findFirst();
            if (file.isPresent()) {
                // Box émettrice : les routes entrantes centrales peuvent choisir les PACS selon elle.
                UUID origin = peers.findByName(transfer.peerName()).map(Peer::boxId).orElse(null);
                start(new Job(transfer, a, part, file.get(), origin));
                return; // la suite une fois ce paquet restitué
            }
        }
        if (transfer.restoredParts().size() < parts.size()) {
            return; // en attente d'autres paquets
        }
        if (transfer.restoredInstances() != transfer.expectedInstances()) {
            failure.accept(transfer, "Étude incomplète : " + transfer.restoredInstances() + " instance(s) sur "
                    + transfer.expectedInstances());
            return;
        }
        InboundTransfer restored = transfer.restored(clock.instant());
        inbound.saveTransfer(restored);
        LOG.log(Level.INFO, "Transfert {0} de {1} restitué au PACS local ({2} instance(s))", transfer.transferId(),
                transfer.peerName(), restored.restoredInstances());
        completed.accept(restored);
    }

    private void start(Job job) {
        Key key = Key.of(job.transfer());
        running.add(key);
        try {
            restoring.execute(() -> restore(job));
        } catch (RejectedExecutionException e) { // arrêt de la box : reprise au démarrage
            running.remove(key);
            throw e;
        }
    }

    /** Sur le fil des restitutions. */
    private void restore(Job job) {
        PacketRestorer.Restored restored = null;
        Throwable error = null;
        try {
            restored = restorer.restore(job.origin(), job.transfer(), job.announcement(), job.part(),
                    job.file().file());
        } catch (Throwable e) { // quelle que soit la panne, sinon le transfert resterait « en restitution »
            error = e;
        }
        PacketRestorer.Restored result = restored;
        Throwable cause = error;
        executor.execute(() -> {
            try {
                finish(job, result, cause);
            } catch (RuntimeException e) { // base indisponible, par exemple : repris au prochain passage
                LOG.log(Level.ERROR, "Fin de restitution du transfert " + job.transfer().transferId()
                        + " non enregistrée", e);
            }
        });
    }

    private void finish(Job job, PacketRestorer.Restored result, Throwable error) {
        running.remove(Key.of(job.transfer()));
        Optional<InboundTransfer> current = inbound.findTransfer(job.transfer().peerName(),
                job.transfer().transferId());
        // Pendant la restitution, le transfert a pu échouer (un autre paquet perdu) ou être relancé : ce résultat est
        // celui de la tentative précédente, dont les paquets ont pu être supprimés. Il ne compte pas.
        boolean overtaken = current.filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .filter(t -> t.announcement().equals(job.transfer().announcement())).isEmpty();
        if (!overtaken && error != null) {
            failure.accept(current.get(), "Restitution impossible : " + error.getMessage());
            return;
        }
        if (!overtaken) {
            InboundTransfer transfer = current.get();
            InboundTransfer progressed = transfer.partRestored(job.part().index(), result.instances(),
                    result.expected(), clock.instant());
            inbound.saveTransfer(progressed);
            LOG.log(Level.INFO, "Transfert {0} de {1} : paquet {2}/{3} restitué au PACS local ({4} instance(s), "
                    + "{5}/{3} paquet(s))", transfer.transferId(), transfer.peerName(), job.part().index(),
                    job.part().count(), result.instances(), progressed.restoredParts().size());
            packets.discardRestored(transfer.peerName(), job.part().fileName());
        }
        advance(job.transfer().peerName(), job.transfer().packageGroupId());
    }
}
