package com.imagunity.orchestration;

import com.imagunity.directory.SealedFiles;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.domain.storage.FileDigests;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

/** Envoi d'un transfert empaqueté : chiffrement de ses paquets, remise au transport, annonce au destinataire. */
final class PacketSender {

    private static final System.Logger LOG = System.getLogger(PacketSender.class.getName());

    private final TransferRepository transfers;
    private final PeerRepository peers;
    private final TransportPort transport;
    private final Clock clock;
    private final TransferMessages messages;
    private final PeerAuthorization authorization;
    private final PacketEncryption encryption;
    private final BiConsumer<Transfer, String> failure;

    /** @param failure met un transfert en échec, avec son motif */
    PacketSender(TransferRepository transfers, PeerRepository peers, TransportPort transport, Clock clock,
                 TransferMessages messages, PeerSecurity security, BiConsumer<Transfer, String> failure) {
        this.transfers = transfers;
        this.peers = peers;
        this.transport = transport;
        this.clock = clock;
        this.messages = messages;
        this.authorization = security.authorization();
        this.encryption = security.encryption();
        this.failure = failure;
    }

    /**
     * Chiffre pour le destinataire, puis confie au transport, les paquets qui ne l'ont pas encore été ; une fois tous
     * confiés, annonce le transfert sans attendre la fin du dépôt : le destinataire restitue chaque paquet dès qu'il
     * l'a reçu (les séries prioritaires d'abord).
     */
    void hand(Transfer transfer) {
        Optional<Peer> peer = peerOf(transfer);
        if (peer.isEmpty()) {
            return;
        }
        for (TransferPart part : transfers.parts(transfer.id())) {
            if (part.transportFileId() != null) {
                continue; // déjà confié : le transport poursuit le dépôt de lui-même
            }
            String label = "paquet " + part.index() + "/" + part.count();
            try {
                part = seal(peer.get(), part);
            } catch (IOException | RuntimeException e) {
                failure.accept(transfer, "Chiffrement du " + label + " impossible : " + e.getMessage());
                return;
            }
            try {
                long fileId = transport.sendFile(new PeerId(peer.get().transportPeerId()), part.file());
                transfers.updatePart(part.handedOver(fileId));
            } catch (RuntimeException e) {
                // TransportException, mais aussi état du transport non enregistré (disque plein, fichier verrouillé) :
                // non rattrapée, elle laisserait le transfert « empaqueté » sans nouvel essai avant un redémarrage.
                failure.accept(transfer, "Envoi du " + label + " impossible : " + e.getMessage());
                return;
            }
        }
        transfers.find(transfer.id()).filter(t -> t.state() == TransferState.PACKAGED).ifPresent(this::announce);
    }

    /**
     * Remplace un paquet en clair par sa version chiffrée pour le destinataire : le chiffré, puis son enregistrement,
     * sont forcés sur le disque avant que le clair soit supprimé. Un paquet déjà chiffré (relance) repart tel quel.
     */
    private TransferPart seal(Peer peer, TransferPart part) throws IOException {
        if (part.file().getFileName().toString().endsWith(SealedFiles.EXTENSION)) {
            return part;
        }
        Path sealed = encryption.seal(peer, part.file());
        if (sealed.equals(part.file())) {
            return part;
        }
        DurableFiles.force(sealed);
        DurableFiles.force(sealed.toAbsolutePath().getParent());
        TransferPart replaced = part.sealedAs(sealed, Files.size(sealed), FileDigests.sha256(sealed));
        transfers.updatePart(replaced);
        transfers.sync();
        Files.delete(part.file());
        return replaced;
    }

    /** Annonce au destinataire un transfert dont tous les paquets sont confiés au transport. */
    void announce(Transfer transfer) {
        Optional<PeerId> peer = peerOf(transfer).map(p -> new PeerId(p.transportPeerId()));
        if (peer.isEmpty()) {
            return;
        }
        List<TransferAnnouncement.Part> parts = TransferAnnouncement.partsOf(transfers.parts(transfer.id()));
        Instant now = clock.instant(); // la même date dans l'annonce et en base : elle identifie la tentative
        TransferAnnouncement announcement = new TransferAnnouncement(transfer.id(), transfer.packageGroupId(),
                transfer.studyInstanceUid(), parts, now);
        try {
            transport.sendMessage(peer.get(), messages.encode(announcement));
        } catch (RuntimeException e) { // comme pour l'envoi d'un paquet
            failure.accept(transfer, "Annonce impossible : " + e.getMessage());
            return;
        }
        transfers.update(transfer.moveTo(TransferState.ANNOUNCED, now));
        LOG.log(Level.INFO, "Transfert {0} annoncé à {1} ({2} paquet(s))", transfer.id(), transfer.destination(),
                parts.size());
    }

    /** Retire des relais les paquets déposés ; un échec n'est que journalisé (ils expireront d'eux-mêmes). */
    void discardFromRelays(Transfer transfer) {
        for (TransferPart part : transfers.parts(transfer.id())) {
            if (part.transportFileId() == null) {
                continue;
            }
            try {
                transport.discardSentFile(part.transportFileId());
            } catch (RuntimeException e) { // quelle que soit la panne, l'accusé doit être traité
                LOG.log(Level.WARNING, "Paquet {0}/{1} du transfert {2} non retiré des relais : {3}", part.index(),
                        part.count(), transfer.id(), e.getMessage());
            }
        }
    }

    /** Destinataire du transfert ; vide, et transfert en échec, s'il est inconnu ou refusé par l'annuaire. */
    private Optional<Peer> peerOf(Transfer transfer) {
        Optional<Peer> peer = peers.findByName(transfer.destination());
        if (peer.isEmpty()) {
            failure.accept(transfer, "Partenaire non appairé : " + transfer.destination());
            return Optional.empty();
        }
        Optional<String> refusal = authorization.refusal(peer.get());
        if (refusal.isPresent()) {
            failure.accept(transfer, refusal.get());
            return Optional.empty();
        }
        return peer;
    }
}
