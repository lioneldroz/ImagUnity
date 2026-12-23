package com.imagunity.orchestration;

import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Dépôts en mémoire, même contrat que les dépôts SQL. */
final class InMemoryRepositories {

    private InMemoryRepositories() {
    }

    static class Transfers implements TransferRepository {
        final Map<UUID, Transfer> transfers = new LinkedHashMap<>();
        final Map<UUID, List<TransferPart>> parts = new LinkedHashMap<>();

        /** Appels à {@link #sync()}, avec ce qu'il faut vérifier à ce moment. */
        Runnable onSync = () -> { };

        @Override
        public void sync() {
            onSync.run();
        }

        /** Simule une base indisponible à la création d'un transfert. */
        boolean failCreate;

        @Override
        public void create(Transfer t) {
            if (failCreate) {
                throw new IllegalStateException("base indisponible");
            }
            transfers.put(t.id(), t);
        }

        @Override
        public void update(Transfer t) {
            if (transfers.replace(t.id(), t) == null) {
                throw new IllegalStateException("inconnu");
            }
        }

        @Override
        public Optional<Transfer> find(UUID id) {
            return Optional.ofNullable(transfers.get(id));
        }

        @Override
        public List<Transfer> findActive(String study, String calledAet, String destination) {
            return transfers.values().stream()
                    .filter(t -> t.studyInstanceUid().equals(study) && t.calledAet().equals(calledAet)
                            && t.destination().equals(destination))
                    .filter(t -> !t.state().isTerminal())
                    .sorted(Comparator.comparing(Transfer::createdAt).reversed())
                    .toList();
        }

        public final Map<UUID, Map<String, String>> instances = new ConcurrentHashMap<>();

        @Override
        public void saveInstances(UUID transferId, Map<String, String> sha256ByInstance) {
            instances.put(transferId, new HashMap<>(sha256ByInstance));
        }

        @Override
        public Map<String, String> instances(UUID transferId) {
            return instances.getOrDefault(transferId, Map.of());
        }

        @Override
        public List<Transfer> findByStudy(String study, String calledAet, String destination) {
            return transfers.values().stream()
                    .filter(t -> t.studyInstanceUid().equals(study) && t.calledAet().equals(calledAet)
                            && t.destination().equals(destination))
                    .sorted(Comparator.comparing(Transfer::createdAt).reversed()).toList();
        }

        @Override
        public List<Transfer> findByStates(Set<TransferState> states) {
            return transfers.values().stream().filter(t -> states.contains(t.state())).toList();
        }

        @Override
        public List<Transfer> findRecent(int limit) {
            return transfers.values().stream()
                    .sorted(Comparator.comparing(Transfer::updatedAt).reversed()).limit(limit).toList();
        }

        @Override
        public List<Transfer> findFinishedBefore(Instant before, int limit) {
            return transfers.values().stream().filter(t -> t.state().isTerminal() && t.updatedAt().isBefore(before))
                    .sorted(Comparator.comparing(Transfer::updatedAt)).limit(limit).toList();
        }

        @Override
        public void delete(List<UUID> transferIds) {
            transferIds.forEach(id -> {
                transfers.remove(id);
                parts.remove(id);
                instances.remove(id);
            });
        }

        @Override
        public Map<TransferState, Long> countByState() {
            Map<TransferState, Long> counts = new EnumMap<>(TransferState.class);
            transfers.values().forEach(t -> counts.merge(t.state(), 1L, Long::sum));
            return counts;
        }

        @Override
        public void saveParts(UUID transferId, List<TransferPart> list) {
            parts.put(transferId, new ArrayList<>(list));
        }

        @Override
        public void updatePart(TransferPart part) {
            List<TransferPart> list = parts.get(part.transferId());
            list.replaceAll(p -> p.index() == part.index() ? part : p);
        }

        @Override
        public List<TransferPart> parts(UUID transferId) {
            return parts.getOrDefault(transferId, List.of()).stream()
                    .sorted(Comparator.comparingInt(TransferPart::index)).toList();
        }

        @Override
        public Optional<TransferPart> findPartByTransportFileId(long fileId) {
            return parts.values().stream().flatMap(List::stream)
                    .filter(p -> p.transportFileId() != null && p.transportFileId() == fileId)
                    .findFirst();
        }

        Transfer only() {
            if (transfers.size() != 1) {
                throw new AssertionError("attendu un seul transfert, trouvé " + transfers.size());
            }
            return transfers.values().iterator().next();
        }
    }

    static final class Inbound implements com.imagunity.domain.inbound.InboundRepository {
        /** Simule une base indisponible au n-ième enregistrement de transfert à venir (0 : jamais). */
        int failTransferSave;
        final Map<Long, com.imagunity.domain.inbound.InboundFile> files = new LinkedHashMap<>();
        final Map<String, com.imagunity.domain.inbound.InboundTransfer> transfers = new LinkedHashMap<>();

        /** Appels à {@link #sync()}, avec ce qu'il faut vérifier à ce moment. */
        Runnable onSync = () -> { };

        @Override
        public void sync() {
            onSync.run();
        }

        @Override
        public void saveFile(com.imagunity.domain.inbound.InboundFile file) {
            files.put(file.transportFileId(), file);
        }

        @Override
        public Optional<com.imagunity.domain.inbound.InboundFile> findFile(long id) {
            return Optional.ofNullable(files.get(id));
        }

        @Override
        public List<com.imagunity.domain.inbound.InboundFile> findFiles(String peer, String name) {
            List<com.imagunity.domain.inbound.InboundFile> list = new ArrayList<>(files.values().stream()
                    .filter(f -> f.peerName().equals(peer) && f.fileName().equals(name)).toList());
            Collections.reverse(list);
            return list;
        }

        @Override
        public List<com.imagunity.domain.inbound.InboundFile> findFiles(
                com.imagunity.domain.inbound.InboundFile.State state) {
            return files.values().stream().filter(f -> f.state() == state).toList();
        }

        @Override
        public void saveTransfer(com.imagunity.domain.inbound.InboundTransfer t) {
            if (failTransferSave > 0 && --failTransferSave == 0) {
                throw new IllegalStateException("base indisponible");
            }
            transfers.put(t.peerName() + "/" + t.transferId(), t);
        }

        @Override
        public Optional<com.imagunity.domain.inbound.InboundTransfer> findTransfer(String peer, UUID id) {
            return Optional.ofNullable(transfers.get(peer + "/" + id));
        }

        @Override
        public Optional<com.imagunity.domain.inbound.InboundTransfer> findTransferByGroup(String peer, String group) {
            return transfers.values().stream()
                    .filter(t -> t.peerName().equals(peer) && t.packageGroupId().equals(group)).findFirst();
        }

        @Override
        public List<com.imagunity.domain.inbound.InboundTransfer> findTransfers(
                com.imagunity.domain.inbound.InboundTransfer.State state) {
            return transfers.values().stream().filter(t -> t.state() == state).toList();
        }

        @Override
        public List<com.imagunity.domain.inbound.InboundTransfer> findRecentTransfers(int limit) {
            return transfers.values().stream()
                    .sorted(Comparator.comparing(com.imagunity.domain.inbound.InboundTransfer::updatedAt).reversed())
                    .limit(limit).toList();
        }

        @Override
        public Map<com.imagunity.domain.inbound.InboundTransfer.State, Long> countTransfersByState() {
            Map<com.imagunity.domain.inbound.InboundTransfer.State, Long> counts =
                    new EnumMap<>(com.imagunity.domain.inbound.InboundTransfer.State.class);
            transfers.values().forEach(t -> counts.merge(t.state(), 1L, Long::sum));
            return counts;
        }

        @Override
        public int deleteFinishedTransfers(Instant before, int limit) {
            return delete(transfers, limit, t -> t.state() != com.imagunity.domain.inbound.InboundTransfer.State.ANNOUNCED
                    && t.ackSent() && t.updatedAt().isBefore(before));
        }

        @Override
        public int deleteFinishedFiles(Instant before, int limit) {
            return delete(files, limit, f -> f.state() != com.imagunity.domain.inbound.InboundFile.State.DOWNLOADING
                    && f.state() != com.imagunity.domain.inbound.InboundFile.State.DOWNLOADED
                    && f.updatedAt().isBefore(before));
        }

        private static <K, V> int delete(Map<K, V> from, int limit, Predicate<V> finished) {
            List<K> keys = from.entrySet().stream().filter(e -> finished.test(e.getValue())).limit(limit)
                    .map(Map.Entry::getKey).toList();
            keys.forEach(from::remove);
            return keys.size();
        }

        @Override
        public List<com.imagunity.domain.inbound.InboundTransfer> findAwaitingAck() {
            return transfers.values().stream().filter(com.imagunity.domain.inbound.InboundTransfer::awaitsAck).toList();
        }
    }

    static final class Peers implements PeerRepository {
        final Map<String, Peer> peers = new LinkedHashMap<>();

        @Override
        public void save(Peer peer) {
            peers.values().removeIf(p -> p.transportPeerId() == peer.transportPeerId());
            peers.put(peer.name(), peer);
        }

        @Override
        public Optional<Peer> findByName(String name) {
            return Optional.ofNullable(peers.get(name));
        }

        @Override
        public Optional<Peer> findByTransportPeerId(long id) {
            return peers.values().stream().filter(p -> p.transportPeerId() == id).findFirst();
        }

        @Override
        public List<Peer> findAll() {
            return List.copyOf(peers.values());
        }

        @Override
        public void delete(String name) {
            peers.remove(name);
        }
    }
}
