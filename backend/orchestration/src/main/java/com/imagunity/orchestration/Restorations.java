package com.imagunity.orchestration;

import com.imagunity.domain.exam.PacsBusyException;
import com.imagunity.domain.exam.PacsUnavailableException;
import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Restitution au fil de l'eau des transferts reçus : chaque paquet reçu (et annoncé) est vérifié et restitué au PACS
 * sans attendre les autres ; les séries prioritaires, dans les premiers paquets, arrivent ainsi les premières. Une fois
 * tous les paquets restitués, le nombre d'instances est contrôlé et l'accusé part.
 *
 * <p>La restitution elle-même se fait sur ses propres fils : un PACS lent ou figé ne retient ni les envois, ni les
 * autres réceptions. Tout le reste (états, base) reste sur le fil de l'orchestrateur, qui reçoit le résultat. Un
 * transfert n'a qu'un paquet en restitution à la fois.
 *
 * <p>Un PACS injoignable ne met pas le transfert en échec : ses paquets sont gardés, et la restitution reprend au
 * retour du PACS, essayé à chaque {@link #retryWaiting}. L'échec n'est déclaré qu'au bout de {@link #PATIENCE},
 * comptée depuis le démarrage de la box : arrêtée avec son PACS, elle lui laisse le temps de revenir.
 *
 * <p>Plusieurs transferts peuvent être restitués en même temps, mais un PACS ne reçoit qu'une étude à la fois : ceux
 * qui le trouvent occupé font la queue ({@link #queue}), sans retenir de fil.
 */
final class Restorations {

    private static final System.Logger LOG = System.getLogger(Restorations.class.getName());

    /** Attente d'un PACS injoignable avant de déclarer l'échec du transfert. */
    static final Duration PATIENCE = Duration.ofHours(24);
    /** Plus long délai entre deux essais d'un PACS qui répond, mais où l'envoi n'aboutit pas. */
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(30);

    /**
     * Transfert dont le PACS est injoignable.
     *
     * @param pacs     le PACS en cause
     * @param since    premier essai manqué
     * @param last     dernier essai manqué
     * @param attempts nombre d'essais manqués
     */
    private record Waiting(String pacs, Instant since, Instant last, int attempts) {

        boolean expired(Instant now) {
            return !now.isBefore(until());
        }

        Instant until() {
            return since.plus(PATIENCE);
        }

        /** Vrai s'il est temps de réessayer : aussitôt, puis après 1, 2, 4… minutes, puis toutes les 30. */
        boolean due(Instant now) {
            Duration pause = attempts == 1 ? Duration.ZERO : Duration.ofMinutes(1L << Math.min(attempts - 2, 5));
            return !now.isBefore(last.plus(pause.compareTo(LONGEST_PAUSE) < 0 ? pause : LONGEST_PAUSE));
        }
    }

    /** Transfert reçu, désigné comme dans la base. */
    private record Key(String peerName, UUID transferId) {

        static Key of(InboundTransfer transfer) {
            return new Key(transfer.peerName(), transfer.transferId());
        }
    }

    /** Paquet confié à un fil de restitution. */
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
    private final Executor probes;
    private final Clock clock;
    private final Consumer<InboundTransfer> completed;
    private final BiConsumer<InboundTransfer, String> failure;
    /** Transferts dont un paquet est en restitution ; lu et modifié sur le fil de l'orchestrateur seulement. */
    private final Set<Key> running = new HashSet<>();
    /** Transferts qui attendent leur PACS ; modifié sur ce même fil, lu aussi par la console. */
    private final Map<Key, Waiting> waiting = new ConcurrentHashMap<>();
    /**
     * Transferts qui ont trouvé leur PACS occupé, et ce PACS, dans l'ordre de passage ; même fil. Le PACS n'est connu
     * qu'une fois le paquet déchiffré et dépaqueté : n'appeler que le suivant évite de refaire ce travail pour tous.
     */
    private final SequencedMap<Key, String> queue = new LinkedHashMap<>();
    /** Transferts appelés de la queue, en restitution, et leur PACS : un seul par PACS ; même fil. */
    private final Map<Key, String> called = new HashMap<>();
    /** PACS dont l'essai est en cours ; même fil. */
    private final Set<String> probing = new HashSet<>();

    /**
     * @param executor  fil de l'orchestrateur
     * @param restoring fils des restitutions
     * @param probes    fil des essais de PACS injoignables
     * @param completed transfert entièrement restitué, déjà enregistré
     * @param failure   met en échec un transfert, avec le motif
     */
    Restorations(InboundRepository inbound, PeerRepository peers, TransferMessages messages, InboundPackets packets,
                 PacketRestorer restorer, Executor executor, Executor restoring, Executor probes,
                 Clock clock, Consumer<InboundTransfer> completed, BiConsumer<InboundTransfer, String> failure) {
        this.inbound = inbound;
        this.peers = peers;
        this.messages = messages;
        this.packets = packets;
        this.restorer = restorer;
        this.executor = executor;
        this.restoring = restoring;
        this.probes = probes;
        this.clock = clock;
        this.completed = completed;
        this.failure = failure;
    }

    /**
     * Poursuit la restitution du transfert de ce groupe de paquets, s'il est en cours, a un paquet à restituer et
     * n'attend pas son PACS, ni son tour.
     */
    void advance(String peerName, String groupId) {
        inbound.findTransferByGroup(peerName, groupId)
                .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .filter(t -> !running.contains(Key.of(t)) && !waiting.containsKey(Key.of(t))
                        && !queue.containsKey(Key.of(t)))
                .ifPresent(this::advance);
    }

    /** Attente en cours de ce transfert ; appelable depuis n'importe quel fil. */
    Optional<PacsWait> pacsWait(InboundTransfer transfer) {
        return Optional.ofNullable(waiting.get(Key.of(transfer)))
                .filter(w -> transfer.state() == InboundTransfer.State.ANNOUNCED)
                .map(w -> new PacsWait(w.pacs(), w.since(), w.until()));
    }

    /** Essaie de nouveau, à part, chaque PACS attendu ; les transferts reprennent s'il répond. */
    void retryWaiting() {
        for (String pacs : waiting.values().stream().map(Waiting::pacs).distinct().toList()) {
            if (probing.add(pacs)) {
                try {
                    probes.execute(() -> {
                        boolean up = answers(pacs);
                        executor.execute(() -> probed(pacs, up));
                    });
                } catch (RejectedExecutionException e) { // arrêt de la box
                    probing.remove(pacs);
                    throw e;
                }
            }
        }
    }

    /** Sur le fil des essais. */
    private boolean answers(String pacs) {
        try {
            return restorer.reachable(pacs);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Essai du PACS " + pacs + " impossible", e);
            return false;
        }
    }

    private void probed(String pacs, boolean up) {
        probing.remove(pacs);
        Instant now = clock.instant();
        Map.copyOf(waiting).forEach((key, wait) -> {
            if (!wait.pacs().equals(pacs) || running.contains(key) || queue.containsKey(key)) {
                return;
            }
            try {
                Optional<InboundTransfer> transfer = inbound.findTransfer(key.peerName(), key.transferId());
                if (transfer.isEmpty()) {
                    waiting.remove(key);
                } else if (up && wait.due(now)) {
                    advance(transfer.get());
                } else if (wait.expired(now)) {
                    abandon(transfer.get(), "PACS " + pacs);
                }
            } catch (RuntimeException e) { // base indisponible, par exemple : les autres transferts reprennent
                LOG.log(Level.ERROR, "Reprise du transfert " + key.transferId() + " impossible", e);
            }
        });
    }

    /** Le PACS n'a pas répondu : le transfert l'attend, sauf s'il l'a déjà trop attendu. */
    private void await(InboundTransfer transfer, PacsUnavailableException cause) {
        Key key = Key.of(transfer);
        Instant now = clock.instant();
        Waiting before = waiting.get(key);
        Waiting wait = before == null ? new Waiting(cause.pacs(), now, now, 1)
                : new Waiting(cause.pacs(), before.since(), now, before.attempts() + 1);
        if (wait.expired(now)) {
            abandon(transfer, cause.getMessage());
            return;
        }
        waiting.put(key, wait);
        LOG.log(before == null ? Level.WARNING : Level.DEBUG, "Transfert {0} de {1} : {2}. Paquets gardés, "
                + "restitution au retour du PACS (attendu {3} h)", transfer.transferId(), transfer.peerName(),
                cause.getMessage(), PATIENCE.toHours());
    }

    private void abandon(InboundTransfer transfer, String reason) {
        failure.accept(transfer, "PACS sans réponse depuis " + PATIENCE.toHours() + " h : " + reason);
    }

    /** Le transfert a échoué : relancé, il repartira sans attendre. */
    void forget(InboundTransfer transfer) {
        waiting.remove(Key.of(transfer));
        queue.remove(Key.of(transfer));
    }

    /** Le PACS reçoit une autre étude : ce transfert attend son tour, en tête s'il avait déjà été appelé. */
    private void queue(InboundTransfer transfer, PacsBusyException cause, boolean wasCalled) {
        Key key = Key.of(transfer);
        if (wasCalled) {
            queue.putFirst(key, cause.pacs());
        } else {
            queue.putLast(key, cause.pacs());
        }
        LOG.log(Level.DEBUG, "Transfert {0} de {1} : {2}, à son tour ensuite", transfer.transferId(),
                transfer.peerName(), cause.getMessage());
    }

    /** Ce PACS s'est libéré : le premier transfert qui l'attend reprend, sauf si un autre a déjà été appelé. */
    private void callNext(String pacs) {
        while (!called.containsValue(pacs)) {
            Optional<Key> next = queue.entrySet().stream().filter(e -> e.getValue().equals(pacs))
                    .map(Map.Entry::getKey).findFirst();
            if (next.isEmpty()) {
                return;
            }
            Key key = next.get();
            queue.remove(key);
            try {
                inbound.findTransfer(key.peerName(), key.transferId())
                        .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED).ifPresent(this::advance);
            } catch (RuntimeException e) { // base indisponible, par exemple : repris au prochain passage
                LOG.log(Level.ERROR, "Reprise du transfert " + key.transferId() + " impossible", e);
            }
            if (running.contains(key)) {
                called.put(key, pacs);
            }
        }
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

    /** Sur un fil des restitutions. */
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
        Key key = Key.of(job.transfer());
        running.remove(key);
        String pacs = called.remove(key);
        try {
            finish(job, result, error, pacs);
        } finally {
            boolean stillBusy = false;
            if (error instanceof PacsBusyException busy) {
                stillBusy = busy.pacs().equals(pacs);
                busy.free().whenComplete((nothing, e) -> executor.execute(() -> callNext(busy.pacs())));
            }
            if (pacs != null && !stillBusy) {
                callNext(pacs);
            }
        }
    }

    /** @param pacs PACS pour lequel ce transfert avait été appelé de la queue, ou {@code null} */
    private void finish(Job job, PacketRestorer.Restored result, Throwable error, String pacs) {
        Optional<InboundTransfer> current = inbound.findTransfer(job.transfer().peerName(),
                job.transfer().transferId());
        // Pendant la restitution, le transfert a pu échouer (un autre paquet perdu) ou être relancé : ce résultat est
        // celui de la tentative précédente, dont les paquets ont pu être supprimés. Il ne compte pas.
        boolean overtaken = current.filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .filter(t -> t.announcement().equals(job.transfer().announcement())).isEmpty();
        if (!overtaken && error instanceof PacsBusyException busy) {
            queue(current.get(), busy, pacs != null);
            return;
        }
        if (!overtaken && error instanceof PacsUnavailableException unavailable) {
            await(current.get(), unavailable);
            return;
        }
        if (!overtaken && error != null) {
            failure.accept(current.get(), "Restitution impossible : " + error.getMessage());
            return;
        }
        boolean othersWait = pacs != null && queue.containsValue(pacs);
        if (!overtaken) {
            InboundTransfer transfer = current.get();
            waiting.remove(Key.of(transfer));
            InboundTransfer progressed = transfer.partRestored(job.part().index(), result.instances(),
                    result.expected(), clock.instant());
            inbound.saveTransfer(progressed);
            LOG.log(Level.INFO, "Transfert {0} de {1} : paquet {2}/{3} restitué au PACS local ({4} instance(s), "
                    + "{5}/{3} paquet(s))", transfer.transferId(), transfer.peerName(), job.part().index(),
                    job.part().count(), result.instances(), progressed.restoredParts().size());
            packets.discardRestored(transfer.peerName(), job.part().fileName());
            if (othersWait && progressed.restoredParts().size() < job.part().count()) {
                queue.putLast(Key.of(transfer), pacs); // un paquet chacun, tant que d'autres attendent ce PACS
                return;
            }
        }
        advance(job.transfer().peerName(), job.transfer().packageGroupId());
    }
}
