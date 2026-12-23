package com.imagunity.orchestration;

import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * Paquets proposés par les partenaires : téléchargement dans le dossier de réception, suivi en base, suppression des
 * copies en double et des paquets d'un transfert en échec.
 */
final class InboundPackets {

    private static final System.Logger LOG = System.getLogger(InboundPackets.class.getName());

    /** Garde d'un paquet arrivé après l'échec de son transfert, au cas où l'émetteur relance. */
    private static final Duration KEEP_FAILED = Duration.ofDays(8);
    /** Garde d'un paquet jamais annoncé : l'émetteur, éteint après son envoi par exemple, peut l'annoncer tard. */
    private static final Duration KEEP_UNANNOUNCED = Duration.ofDays(30);

    /** Paquets d'un même envoi. */
    private record Group(String peerName, String id) {

        static Group of(InboundFile file) {
            return new Group(file.peerName(), PacketName.groupOf(file.fileName()));
        }
    }

    private final InboundRepository inbound;
    private final TransportPort transport;
    private final Path inboxDir;
    private final long maxFileSize;
    private final Clock clock;
    private final TransferMessages messages;
    private final BiConsumer<String, String> arrival;
    private final BiConsumer<InboundTransfer, String> failure;

    /**
     * @param arrival paquet reçu : partenaire, groupe de paquets
     * @param failure met en échec le transfert qui attendait un paquet, avec le motif
     */
    InboundPackets(InboundRepository inbound, TransportPort transport, Path inboxDir, long maxFileSize, Clock clock,
                   TransferMessages messages, BiConsumer<String, String> arrival,
                   BiConsumer<InboundTransfer, String> failure) {
        this.inbound = inbound;
        this.transport = transport;
        this.inboxDir = inboxDir;
        this.maxFileSize = maxFileSize;
        this.clock = clock;
        this.messages = messages;
        this.arrival = arrival;
        this.failure = failure;
    }

    /** Télécharge le paquet que propose ce partenaire, sauf s'il est irrecevable ou déjà restitué. */
    void onOffered(Peer peer, TransportEvent.FileOffered offered) {
        if (!PacketName.isValid(offered.fileName())) {
            LOG.log(Level.WARNING, "Fichier de {0} au nom non conforme : ignoré", peer.name());
            return;
        }
        if (offered.size() <= 0 || offered.size() > maxFileSize) {
            LOG.log(Level.WARNING, "Fichier de {0} de taille non admise ({1} octets) : ignoré", peer.name(),
                    offered.size());
            return;
        }
        Optional<InboundFile> known = inbound.findFile(offered.fileId());
        if (known.isPresent()) {
            if (known.get().state() == InboundFile.State.DOWNLOADING) {
                // Offre rejouée au redémarrage : le fichier a pu être noté sans que son téléchargement soit lancé
                // (arrêt entre les deux). Le transport ne relance pas deux fois un téléchargement en cours.
                try {
                    transport.receiveFile(offered.fileId(), known.get().file());
                } catch (RuntimeException e) { // voir plus bas
                    fileFailed(known.get(), "Téléchargement impossible : " + e.getMessage());
                }
            }
            return;
        }
        if (inbound.findTransferByGroup(peer.name(), PacketName.groupOf(offered.fileName()))
                .filter(t -> t.state() == InboundTransfer.State.RESTORED).isPresent()) {
            LOG.log(Level.INFO, "Paquet {0} d''un transfert déjà restitué : ignoré", offered.fileName());
            return;
        }
        Path target = inboxDir.resolve(peer.name()).resolve(offered.fileId() + "-" + offered.fileName());
        InboundFile file = new InboundFile(offered.fileId(), peer.name(), offered.fileName(), offered.size(),
                InboundFile.State.DOWNLOADING, target, clock.instant());
        inbound.saveFile(file);
        try {
            Files.createDirectories(target.getParent());
            transport.receiveFile(offered.fileId(), target);
            LOG.log(Level.INFO, "Téléchargement de {0} depuis {1}", offered.fileName(), peer.name());
        } catch (IOException | RuntimeException e) {
            // TransportException, mais aussi état du transport non enregistré (disque plein, fichier verrouillé) : non
            // rattrapée, elle laisserait le fichier « en téléchargement », et l'émetteur sans accusé.
            fileFailed(file, "Téléchargement impossible : " + e.getMessage());
        }
    }

    /** Paquet reçu ; signalé de nouveau après une erreur, il reprend même si son arrivée est déjà enregistrée. */
    void onReceived(TransportEvent.FileReceived received) {
        Optional<InboundFile> file = inbound.findFile(received.fileId()).filter(f ->
                f.state() == InboundFile.State.DOWNLOADING || f.state() == InboundFile.State.DOWNLOADED);
        if (file.isEmpty()) {
            return;
        }
        if (file.get().state() == InboundFile.State.DOWNLOADING) {
            Path path = received.path() != null ? received.path() : file.get().file();
            inbound.saveFile(file.get().downloaded(path, clock.instant()));
        }
        arrival.accept(file.get().peerName(), PacketName.groupOf(file.get().fileName()));
        discardIfAlreadyRestored(file.get());
    }

    /**
     * Copie en double d'un paquet déjà restitué (le même paquet proposé deux fois, par exemple après un redémarrage de
     * l'émetteur) : supprimée dès son arrivée, sinon elle resterait sur le disque.
     *
     * <p>Les rangs déjà restitués ne comptent que pour un transfert en cours ({@code ANNOUNCED}). Pour un transfert
     * {@code FAILED}, la copie reçue est celle d'une relance dont l'annonce n'est pas encore arrivée : cette annonce
     * remettra les rangs restitués à zéro et aura besoin de la copie.
     */
    private void discardIfAlreadyRestored(InboundFile received) {
        Optional<InboundTransfer> transfer = inbound.findTransferByGroup(received.peerName(),
                PacketName.groupOf(received.fileName()));
        if (transfer.isEmpty()) {
            return;
        }
        boolean restored = transfer.get().state() == InboundTransfer.State.RESTORED
                || (transfer.get().state() == InboundTransfer.State.ANNOUNCED
                        && messages.decodeAnnouncement(transfer.get().announcement()).stream()
                                .flatMap(a -> a.parts().stream())
                                .anyMatch(p -> p.fileName().equals(received.fileName())
                                        && transfer.get().restoredParts().contains(p.index())));
        if (restored) {
            discardRestored(received.peerName(), received.fileName());
        }
    }

    /**
     * Supprime les fichiers reçus d'un paquet restitué, une fois sûr que la base a gardé sa restitution : après un
     * arrêt brutal, elle pourrait sinon l'avoir oubliée alors que le paquet n'existe plus, et le transfert échouerait.
     * Dans le doute, ils sont gardés : au prochain démarrage, le paquet sera reconnu comme déjà restitué.
     */
    void discardRestored(String peerName, String fileName) {
        List<InboundFile> copies = inbound.findFiles(peerName, fileName).stream()
                .filter(f -> f.state() == InboundFile.State.DOWNLOADED).toList();
        if (copies.isEmpty()) {
            return;
        }
        try {
            inbound.sync();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Base non forcée sur le disque : paquet restitué " + fileName + " gardé", e);
            return;
        }
        for (InboundFile copy : copies) {
            inbound.saveFile(copy.with(InboundFile.State.CONSUMED, clock.instant()));
            LocalFiles.delete(copy.file());
        }
    }

    void onFailed(TransportEvent.FileFailed failed) {
        inbound.findFile(failed.fileId())
                .filter(f -> f.state() == InboundFile.State.DOWNLOADING)
                .ifPresent(f -> fileFailed(f, "Transport : " + failed.reason()));
    }

    private void fileFailed(InboundFile file, String rawReason) {
        // Motif venu du relais ou du pair : sans caractère de contrôle (journaux), longueur bornée (base).
        String reason = Reasons.clean(rawReason);
        inbound.saveFile(file.with(InboundFile.State.FAILED, clock.instant()));
        if (file.file() != null) {
            LocalFiles.delete(file.file()); // téléchargement partiel : ne pas encombrer le disque
        }
        LOG.log(Level.WARNING, "Réception de {0} en échec : {1}", file.fileName(), reason);
        // Une autre copie du même paquet, reçue ou en cours, peut encore servir : le transfert attend.
        boolean otherCopy = inbound.findFiles(file.peerName(), file.fileName()).stream()
                .anyMatch(f -> f.transportFileId() != file.transportFileId()
                        && (f.state() == InboundFile.State.DOWNLOADED || f.state() == InboundFile.State.DOWNLOADING));
        if (otherCopy) {
            return;
        }
        inbound.findTransferByGroup(file.peerName(), PacketName.groupOf(file.fileName()))
                .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .ifPresent(t -> failure.accept(t, reason));
    }

    /**
     * Supprime les paquets que plus rien n'attend, et qui resteraient sinon sur le disque : arrivés après l'échec de
     * leur transfert et jamais relancés ({@link #KEEP_FAILED}), ou jamais annoncés ({@link #KEEP_UNANNOUNCED}).
     */
    void discardAbandoned() {
        Map<Group, List<InboundFile>> groups = inbound.findFiles(InboundFile.State.DOWNLOADED).stream()
                .collect(Collectors.groupingBy(Group::of));
        groups.forEach((group, files) -> {
            // Le plus récent compte pour tous : un envoi lent n'est pas amputé de ses premiers paquets.
            Instant last = files.stream().map(InboundFile::updatedAt).max(Comparator.naturalOrder()).orElseThrow();
            Optional<InboundTransfer> transfer = inbound.findTransferByGroup(group.peerName(), group.id());
            if (transfer.isEmpty()) {
                if (olderThan(KEEP_UNANNOUNCED, last)) {
                    discard(files);
                    LOG.log(Level.WARNING, "{0} paquet(s) de {1} jamais annoncé(s), supprimé(s) après {2} jours : "
                            + "groupe {3}", files.size(), group.peerName(), KEEP_UNANNOUNCED.toDays(), group.id());
                }
            } else if (transfer.get().state() == InboundTransfer.State.FAILED && olderThan(KEEP_FAILED, last)
                    && olderThan(KEEP_FAILED, transfer.get().updatedAt())) {
                discard(files);
                LOG.log(Level.INFO, "{0} paquet(s) du transfert en échec {1}, jamais relancé, supprimé(s)",
                        files.size(), transfer.get().transferId());
            }
        });
    }

    private boolean olderThan(Duration age, Instant date) {
        return date.isBefore(clock.instant().minus(age));
    }

    private void discard(List<InboundFile> files) {
        files.forEach(f -> inbound.saveFile(f.with(InboundFile.State.FAILED, clock.instant())));
        inbound.sync(); // la base ne doit plus compter sur ces fichiers, même après un arrêt brutal
        files.forEach(f -> LocalFiles.delete(f.file()));
    }

    /** Écarte les paquets reçus d'un transfert en échec : une relance repartira de paquets neufs. */
    void discardAll(InboundTransfer transfer) {
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        for (TransferAnnouncement.Part part : a.parts()) {
            for (InboundFile file : inbound.findFiles(transfer.peerName(), part.fileName())) {
                if (file.state() != InboundFile.State.DOWNLOADED) {
                    continue;
                }
                inbound.saveFile(file.with(InboundFile.State.FAILED, clock.instant()));
                LocalFiles.delete(file.file());
            }
        }
    }
}
