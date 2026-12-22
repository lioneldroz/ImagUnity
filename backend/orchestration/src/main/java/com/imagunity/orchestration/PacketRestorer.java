package com.imagunity.orchestration;

import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.storage.FileDigests;
import com.imagunity.packaging.PackageManifest;
import com.imagunity.packaging.PackageReader;
import com.imagunity.packaging.UnpackedPackage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Restitution d'un paquet reçu : le vérifie, le déchiffre, le dépaquette, puis envoie ses instances au PACS local. Le
 * paquet vient d'un partenaire : tout écart avec l'annonce le fait refuser.
 */
final class PacketRestorer {

    private final PeerRepository peers;
    private final PackageReader reader;
    private final StudyRestorer restorer;
    private final PacketEncryption encryption;
    private final Path inboxDir;
    private final Clock clock;

    PacketRestorer(PeerRepository peers, PackageReader reader, StudyRestorer restorer, PacketEncryption encryption,
                   Path inboxDir, Clock clock) {
        this.peers = peers;
        this.reader = reader;
        this.restorer = restorer;
        this.encryption = encryption;
        this.inboxDir = inboxDir;
        this.clock = clock;
    }

    /**
     * @return le transfert, avec ce paquet restitué (pas encore enregistré)
     * @throws IOException si le paquet est refusé, ou n'a pas pu être restitué
     */
    InboundTransfer restore(InboundTransfer transfer, TransferAnnouncement a, TransferAnnouncement.Part part,
                            Path packet) throws IOException {
        Path work = inboxDir.resolve(transfer.peerName()).resolve("restore-" + transfer.transferId() + "-"
                + part.index());
        // Restes d'une restitution interrompue (arrêt de la box pendant le dépaquetage) : on repart de zéro, sinon
        // le dépaquetage refuserait d'écraser les fichiers déjà extraits et le transfert échouerait.
        LocalFiles.deleteTree(work);
        try {
            if (Files.size(packet) != part.size() || !FileDigests.sha256(packet).equals(part.sha256())) {
                throw new IOException("Empreinte du paquet " + part.index() + "/" + part.count()
                        + " différente de l'annonce");
            }
            Path plain = encryption.open(packet, part.fileName(), work.resolve("clair"));
            UnpackedPackage unpacked = reader.unpack(plain, work.resolve("paquet"));
            if (!plain.equals(packet)) {
                Files.delete(plain); // déchiffré, puis dépaqueté : la copie en clair ne sert plus
            }
            PackageManifest m = unpacked.manifest();
            if (!m.packageGroupId().equals(a.packageGroupId()) || m.partIndex() != part.index()
                    || m.partCount() != part.count() || !m.studyInstanceUid().equals(a.studyInstanceUid())) {
                throw new IOException("Manifeste du paquet " + part.index() + " différent de l'annonce");
            }
            if (transfer.expectedInstances() >= 0 && transfer.expectedInstances() != m.studyTotals().instances()) {
                throw new IOException("Paquet " + part.index() + " : nombre d'instances de l'étude différent");
            }
            List<StudyRestorer.Instance> instances = new ArrayList<>();
            for (UnpackedPackage.Instance instance : unpacked.instances()) {
                instances.add(new StudyRestorer.Instance(instance.seriesInstanceUid(),
                        instance.entry().sopInstanceUid(), instance.file()));
            }
            // Box émettrice : les routes entrantes centrales peuvent choisir les PACS selon elle.
            UUID origin = peers.findByName(transfer.peerName()).map(Peer::boxId).orElse(null);
            restorer.restore(origin, a.studyInstanceUid(), instances);
            return transfer.partRestored(part.index(), instances.size(), m.studyTotals().instances(),
                    clock.instant());
        } finally {
            LocalFiles.deleteTree(work);
        }
    }
}
