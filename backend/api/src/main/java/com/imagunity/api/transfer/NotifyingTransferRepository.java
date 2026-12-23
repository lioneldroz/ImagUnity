package com.imagunity.api.transfer;

import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link TransferRepository} qui signale aux consoles chaque transfert créé ou modifié (événement {@code transfer}).
 */
public final class NotifyingTransferRepository implements TransferRepository {

    private static final System.Logger LOG = System.getLogger(NotifyingTransferRepository.class.getName());

    private final TransferRepository delegate;
    private final ConsoleEvents events;
    private final ConsoleProperties properties;
    private final Clock clock;

    public NotifyingTransferRepository(TransferRepository delegate, ConsoleEvents events, ConsoleProperties properties,
                                       Clock clock) {
        this.delegate = delegate;
        this.events = events;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void create(Transfer transfer) {
        delegate.create(transfer);
        notify(transfer);
    }

    @Override
    public void update(Transfer transfer) {
        delegate.update(transfer);
        notify(transfer);
    }

    @Override
    public void updatePart(TransferPart part) {
        delegate.updatePart(part);
        try {
            delegate.find(part.transferId()).ifPresent(this::notify); // avancement du dépôt
        } catch (RuntimeException e) {
            // Le paquet est enregistré : la console se rafraîchira plus tard, l'envoi continue.
            LOG.log(Level.WARNING, "Avancement du transfert {0} non signalé à la console : {1}", part.transferId(), e);
        }
    }

    private void notify(Transfer transfer) {
        events.publish("transfer", TransferViews.Outbound.of(transfer, clock.instant(), properties.ackOverdue()));
    }

    @Override
    public void sync() {
        delegate.sync();
    }

    @Override
    public Optional<Transfer> find(UUID id) {
        return delegate.find(id);
    }

    @Override
    public List<Transfer> findActive(String studyInstanceUid, String calledAet, String destination) {
        return delegate.findActive(studyInstanceUid, calledAet, destination);
    }

    @Override
    public List<Transfer> findByStates(Set<TransferState> states) {
        return delegate.findByStates(states);
    }

    @Override
    public List<Transfer> findRecent(int limit) {
        return delegate.findRecent(limit);
    }

    @Override
    public Map<TransferState, Long> countByState() {
        return delegate.countByState();
    }

    @Override
    public void saveParts(UUID transferId, List<TransferPart> parts) {
        delegate.saveParts(transferId, parts);
    }

    @Override
    public List<TransferPart> parts(UUID transferId) {
        return delegate.parts(transferId);
    }

    @Override
    public Optional<TransferPart> findPartByTransportFileId(long transportFileId) {
        return delegate.findPartByTransportFileId(transportFileId);
    }

    @Override
    public void saveInstances(UUID transferId, Map<String, String> sha256ByInstance) {
        delegate.saveInstances(transferId, sha256ByInstance);
    }

    @Override
    public Map<String, String> instances(UUID transferId) {
        return delegate.instances(transferId);
    }

    @Override
    public List<Transfer> findByStudy(String studyInstanceUid, String calledAet, String destination) {
        return delegate.findByStudy(studyInstanceUid, calledAet, destination);
    }

    @Override
    public List<Transfer> findFinishedBefore(Instant before, int limit) {
        return delegate.findFinishedBefore(before, limit);
    }

    @Override
    public void delete(List<UUID> transferIds) {
        delegate.delete(transferIds);
    }
}
