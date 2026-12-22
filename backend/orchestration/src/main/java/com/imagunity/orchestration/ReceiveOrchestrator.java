package com.imagunity.orchestration;

import com.imagunity.directory.SealedFiles;
import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.packaging.PackageManifest;
import com.imagunity.packaging.PackageReader;
import com.imagunity.packaging.UnpackedPackage;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
 * partir, il est renvoyé au redémarrage.
 *
 * <p>Relance par l'émetteur : une nouvelle annonce d'un transfert en échec (même groupe de paquets) ouvre une
 * nouvelle tentative ; les paquets de la tentative ratée ont été écartés à l'échec. Une nouvelle annonce d'un
 * transfert déjà restitué ne déclenche qu'un nouvel accusé, et ses paquets ne sont pas retéléchargés.
 * Une annonce déjà reçue (même date d'émission, rejouée par le rattrapage du transport) est ignorée.
 *
 * <p>Ce qui vient d'un partenaire n'est pas fiable :
 * <ul>
 *   <li>seuls les partenaires appairés sont écoutés ;</li>
 *   <li>un fichier n'est téléchargé que si son nom suit le format des paquets et si sa taille est bornée ;</li>
 *   <li>une annonce mal formée est ignorée ;</li>
 *   <li>chaque paquet doit avoir la taille et l'empreinte SHA-256 annoncées ; chiffré pour cette box
 *       ({@link PacketEncryption}), il doit se déchiffrer ; il doit ensuite passer les contrôles du
 *       {@link PackageReader}, et son manifeste correspondre à l'annonce ;</li>
 *   <li>le {@link StudyRestorer} valide chaque instance avant de l'envoyer au PACS.</li>
 * </ul>
 *
 * <p>Toutes les étapes s'exécutent sur l'{@link Executor} fourni, prévu à un seul fil.
 */
public final class ReceiveOrchestrator {

    private static final System.Logger LOG = System.getLogger(ReceiveOrchestrator.class.getName());
    private static final String UUID_REGEX = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    static final Pattern FILE_NAME = Pattern.compile("(" + UUID_REGEX + ")-([1-9][0-9]{0,3})-of-([1-9][0-9]{0,3})\\.tar\\.zst(\\.iu1)?");
    private static final Pattern GROUP_ID = Pattern.compile(UUID_REGEX);
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final InboundRepository inbound;
    private final PeerRepository peers;
    private final TransportPort transport;
    private final PackageReader reader;
    private final StudyRestorer restorer;
    private final Path inboxDir;
    private final long maxFileSize;
    private final Executor executor;
    private final Clock clock;
    private final TransferMessages messages;
    private final PeerAuthorization authorization;
    private final PacketEncryption encryption;

    public ReceiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                               PackageReader reader, StudyRestorer restorer, Path inboxDir, long maxFileSize,
                               Executor executor, Clock clock) {
        this(inbound, peers, transport, reader, restorer, inboxDir, maxFileSize, executor, clock,
                PeerAuthorization.allowAll());
    }

    public ReceiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                               PackageReader reader, StudyRestorer restorer, Path inboxDir, long maxFileSize,
                               Executor executor, Clock clock, PeerAuthorization authorization) {
        this(inbound, peers, transport, reader, restorer, inboxDir, maxFileSize, executor, clock, authorization, null);
    }

    /**
     * @param authorization décide si l'on peut recevoir du partenaire (annuaire)
     * @param signer        vérifie les annonces et signe les accusés ({@code null} : messages non signés)
     */
    public ReceiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                               PackageReader reader, StudyRestorer restorer, Path inboxDir, long maxFileSize,
                               Executor executor, Clock clock, PeerAuthorization authorization,
                               MessageSigner signer) {
        this(inbound, peers, transport, reader, restorer, inboxDir, maxFileSize, executor, clock, authorization, signer,
                PacketEncryption.none());
    }

    /**
     * @param encryption déchiffre les paquets chiffrés pour cette box, et refuse les paquets en clair si le chiffrement
     *                   est exigé
     */
    public ReceiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                               PackageReader reader, StudyRestorer restorer, Path inboxDir, long maxFileSize,
                               Executor executor, Clock clock, PeerAuthorization authorization,
                               MessageSigner signer, PacketEncryption encryption) {
        this.authorization = authorization;
        this.encryption = encryption;
        this.messages = new TransferMessages(signer);
        this.inbound = inbound;
        this.peers = peers;
        this.transport = transport;
        this.reader = reader;
        this.restorer = restorer;
        this.inboxDir = inboxDir;
        this.maxFileSize = maxFileSize;
        this.executor = executor;
        this.clock = clock;
    }

    /** S'abonne aux événements du transport, reprend les transferts annoncés et les accusés en attente. */
    public void start() {
        // Fin du traitement rendue au transport : un message qui n'a pas pu être traité sera remis de nouveau.
        transport.subscribe(event -> CompletableFuture.runAsync(() -> onTransportEvent(event), executor));
        run(this::recover);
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
            case TransportEvent.FileReceived received -> onFileReceived(received);
            case TransportEvent.FileFailed failed -> onFileFailed(failed);
            case TransportEvent.MessageReceived message -> onMessage(message);
            default -> {
                // connexion, progression, fin d'envoi : sans objet pour la réception
            }
        }
    }

    // --- Fichiers ---

    private void onFileOffered(TransportEvent.FileOffered offered) {
        Optional<Peer> peer = peers.findByTransportPeerId(offered.peer().value());
        if (peer.isEmpty()) {
            LOG.log(Level.WARNING, "Fichier proposé par un contact non appairé : ignoré");
            return;
        }
        if (refused(peer.get())) {
            return;
        }
        if (!FILE_NAME.matcher(offered.fileName()).matches()) {
            LOG.log(Level.WARNING, "Fichier de {0} au nom non conforme : ignoré", peer.get().name());
            return;
        }
        if (offered.size() <= 0 || offered.size() > maxFileSize) {
            LOG.log(Level.WARNING, "Fichier de {0} de taille non admise ({1} octets) : ignoré", peer.get().name(),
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
        if (inbound.findTransferByGroup(peer.get().name(), groupOf(offered.fileName()))
                .filter(t -> t.state() == InboundTransfer.State.RESTORED).isPresent()) {
            LOG.log(Level.INFO, "Paquet {0} d''un transfert déjà restitué : ignoré", offered.fileName());
            return;
        }
        Path target = inboxDir.resolve(peer.get().name()).resolve(offered.fileId() + "-" + offered.fileName());
        InboundFile file = new InboundFile(offered.fileId(), peer.get().name(), offered.fileName(), offered.size(),
                InboundFile.State.DOWNLOADING, target, clock.instant());
        inbound.saveFile(file);
        try {
            Files.createDirectories(target.getParent());
            transport.receiveFile(offered.fileId(), target);
            LOG.log(Level.INFO, "Téléchargement de {0} depuis {1}", offered.fileName(), peer.get().name());
        } catch (IOException | RuntimeException e) {
            // TransportException, mais aussi état du transport non enregistré (disque plein, fichier verrouillé) : non
            // rattrapée, elle laisserait le fichier « en téléchargement », et l'émetteur sans accusé.
            fileFailed(file, "Téléchargement impossible : " + e.getMessage());
        }
    }

    private void onFileReceived(TransportEvent.FileReceived received) {
        Optional<InboundFile> file = inbound.findFile(received.fileId())
                .filter(f -> f.state() == InboundFile.State.DOWNLOADING);
        if (file.isEmpty()) {
            return;
        }
        Path path = received.path() != null ? received.path() : file.get().file();
        inbound.saveFile(file.get().downloaded(path, clock.instant()));
        tryComplete(file.get().peerName(), groupOf(file.get().fileName()));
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
                groupOf(received.fileName()));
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
            discardCopies(received.peerName(), received.fileName());
        }
    }

    /** Supprime les copies reçues, et pas encore utilisées, d'un paquet déjà restitué. */
    private void discardCopies(String peerName, String fileName) {
        for (InboundFile copy : inbound.findFiles(peerName, fileName)) {
            if (copy.state() != InboundFile.State.DOWNLOADED) {
                continue;
            }
            inbound.saveFile(copy.with(InboundFile.State.CONSUMED, clock.instant()));
            try {
                Files.deleteIfExists(copy.file());
            } catch (IOException e) {
                LOG.log(Level.WARNING, "Copie en double non supprimée : " + copy.file(), e);
            }
            LOG.log(Level.INFO, "Copie en double du paquet {0} supprimée", fileName);
        }
    }

    private void onFileFailed(TransportEvent.FileFailed failed) {
        inbound.findFile(failed.fileId())
                .filter(f -> f.state() == InboundFile.State.DOWNLOADING)
                .ifPresent(f -> fileFailed(f, "Transport : " + failed.reason()));
    }

    private void fileFailed(InboundFile file, String rawReason) {
        // Motif venu du relais ou du pair : sans caractère de contrôle (journaux), longueur bornée (base).
        String reason = SendOrchestrator.sanitize(rawReason);
        inbound.saveFile(file.with(InboundFile.State.FAILED, clock.instant()));
        if (file.file() != null) {
            try {
                java.nio.file.Files.deleteIfExists(file.file()); // téléchargement partiel : ne pas encombrer le disque
            } catch (java.io.IOException e) {
                LOG.log(Level.WARNING, "Fichier partiel non supprimé : {0}", e.getMessage());
            }
        }
        LOG.log(Level.WARNING, "Réception de {0} en échec : {1}", file.fileName(), reason);
        // Une autre copie du même paquet, reçue ou en cours, peut encore servir : le transfert attend.
        boolean otherCopy = inbound.findFiles(file.peerName(), file.fileName()).stream()
                .anyMatch(f -> f.transportFileId() != file.transportFileId()
                        && (f.state() == InboundFile.State.DOWNLOADED || f.state() == InboundFile.State.DOWNLOADING));
        if (otherCopy) {
            return;
        }
        inbound.findTransferByGroup(file.peerName(), groupOf(file.fileName()))
                .filter(t -> t.state() == InboundTransfer.State.ANNOUNCED)
                .ifPresent(t -> fail(t, reason));
    }

    // --- Annonces ---

    private void onMessage(TransportEvent.MessageReceived message) {
        Optional<Peer> peer = peers.findByTransportPeerId(message.peer().value());
        if (peer.isEmpty()) {
            if (TransferMessages.looksLikeAnnouncement(message.text())) {
                LOG.log(Level.WARNING, "Annonce d'un contact non appairé : ignorée");
            }
            return;
        }
        Optional<TransferAnnouncement> announcement = messages.receiveAnnouncement(peer.get(), message.text());
        if (announcement.isEmpty()) {
            return;
        }
        if (refused(peer.get())) {
            return;
        }
        TransferAnnouncement a = announcement.get();
        Optional<String> invalid = validate(a);
        if (invalid.isPresent()) {
            LOG.log(Level.WARNING, "Annonce de {0} invalide ({1}) : ignorée", peer.get().name(), invalid.get());
            return;
        }
        Optional<InboundTransfer> existing = inbound.findTransfer(peer.get().name(), a.transferId());
        Instant createdAt = clock.instant();
        if (existing.isPresent()) {
            InboundTransfer known = existing.get();
            if (isReplay(known, a)) {
                return; // même annonce, rejouée après un redémarrage
            }
            if (known.state() == InboundTransfer.State.RESTORED) {
                sendAck(known); // l'émetteur n'a pas eu l'accusé : il relance, on le lui renvoie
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
        inbound.saveTransfer(new InboundTransfer(a.transferId(), peer.get().name(), a.packageGroupId(),
                a.studyInstanceUid(), a.parts().size(), messages.store(a), InboundTransfer.State.ANNOUNCED, null,
                createdAt, clock.instant()));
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

    static Optional<String> validate(TransferAnnouncement a) {
        if (a.transferId() == null || a.packageGroupId() == null || !GROUP_ID.matcher(a.packageGroupId()).matches()) {
            return Optional.of("identifiants");
        }
        if (!DicomUids.isValid(a.studyInstanceUid())) {
            return Optional.of("Study Instance UID");
        }
        int n = a.parts().size();
        if (n == 0 || n > 9999) {
            return Optional.of("nombre de paquets");
        }
        Set<Integer> indexes = new HashSet<>();
        for (TransferAnnouncement.Part p : a.parts()) {
            boolean ok = p.count() == n && p.index() >= 1 && p.index() <= n && indexes.add(p.index())
                    && isPartName(a.packageGroupId() + "-" + p.index() + "-of-" + n + ".tar.zst", p.fileName())
                    && p.size() > 0 && p.sha256() != null && SHA256.matcher(p.sha256()).matches();
            if (!ok) {
                return Optional.of("paquet " + p.index());
            }
        }
        return Optional.empty();
    }

    private static boolean isPartName(String expected, String fileName) {
        return expected.equals(fileName) || (expected + SealedFiles.EXTENSION).equals(fileName);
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
                discardCopies(peerName, part.fileName());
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
        InboundTransfer restored = transfer.restored(transfer.restoredInstances(), clock.instant());
        inbound.saveTransfer(restored);
        LOG.log(Level.INFO, "Transfert {0} de {1} restitué au PACS local ({2} instance(s))", transfer.transferId(),
                transfer.peerName(), restored.restoredInstances());
        sendAck(restored);
    }

    /** Vérifie, déchiffre, dépaquette et restitue un paquet ; rend le transfert mis à jour, vide en cas d'échec. */
    private Optional<InboundTransfer> restorePart(InboundTransfer transfer, TransferAnnouncement a,
                                                  TransferAnnouncement.Part part, InboundFile file) {
        Path work = inboxDir.resolve(transfer.peerName()).resolve("restore-" + transfer.transferId() + "-"
                + part.index());
        // Restes d'une restitution interrompue (arrêt de la box pendant le dépaquetage) : on repart de zéro, sinon
        // le dépaquetage refuserait d'écraser les fichiers déjà extraits et le transfert échouerait.
        deleteRecursively(work);
        InboundTransfer progressed;
        try {
            if (Files.size(file.file()) != part.size() || !sha256(file.file()).equals(part.sha256())) {
                throw new IOException("Empreinte du paquet " + part.index() + "/" + part.count()
                        + " différente de l'annonce");
            }
            Path plain = encryption.open(file.file(), part.fileName(), work.resolve("clair"));
            UnpackedPackage unpacked = reader.unpack(plain, work.resolve("paquet"));
            if (!plain.equals(file.file())) {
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
            java.util.UUID origin = peers.findByName(transfer.peerName()).map(Peer::boxId).orElse(null);
            restorer.restore(origin, a.studyInstanceUid(), instances);
            progressed = transfer.partRestored(part.index(), instances.size(), m.studyTotals().instances(),
                    clock.instant());
        } catch (IOException | RuntimeException e) {
            fail(transfer, "Restitution impossible : " + e.getMessage());
            return Optional.empty();
        } finally {
            deleteRecursively(work);
        }
        inbound.saveTransfer(progressed);
        inbound.saveFile(file.with(InboundFile.State.CONSUMED, clock.instant()));
        try {
            Files.deleteIfExists(file.file());
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Paquet reçu non supprimé : " + file.file(), e);
        }
        discardCopies(transfer.peerName(), part.fileName());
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
        announced.forEach(t -> tryComplete(t.peerName(), t.packageGroupId()));
        List<InboundTransfer> awaitingAck = inbound.findAwaitingAck();
        if (!awaitingAck.isEmpty()) {
            LOG.log(Level.INFO, "Reprise : {0} accusé(s) à envoyer", awaitingAck.size());
        }
        awaitingAck.forEach(this::sendAck);
    }

    // --- Accusé ---

    /** Envoie l'accusé d'un transfert terminé ; en cas d'échec du transport, il sera renvoyé au redémarrage. */
    private void sendAck(InboundTransfer transfer) {
        Optional<Peer> peer = peers.findByName(transfer.peerName());
        if (peer.isEmpty()) {
            LOG.log(Level.WARNING, "Accusé du transfert {0} non envoyé : partenaire {1} inconnu",
                    transfer.transferId(), transfer.peerName());
            return;
        }
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        boolean restored = transfer.state() == InboundTransfer.State.RESTORED;
        TransferAck ack = new TransferAck(transfer.transferId(), transfer.packageGroupId(),
                restored ? TransferAck.Result.RESTORED : TransferAck.Result.FAILED, transfer.restoredInstances(),
                TransferMessages.partsDigest(a.packageGroupId(), a.parts()),
                restored ? null : truncate(transfer.errorMessage(), TransferAck.MAX_REASON));
        try {
            transport.sendMessage(new PeerId(peer.get().transportPeerId()), messages.encode(ack));
        } catch (RuntimeException e) { // quelle que soit la panne : la reprise des autres transferts doit continuer
            LOG.log(Level.WARNING, "Accusé du transfert {0} non envoyé, nouvel essai au redémarrage : {1}",
                    transfer.transferId(), e.getMessage());
            return;
        }
        inbound.saveTransfer(transfer.acknowledged(clock.instant()));
        LOG.log(Level.INFO, "Accusé {0} du transfert {1} envoyé à {2}", ack.result(), transfer.transferId(),
                transfer.peerName());
    }

    static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    // --- Outils ---

    /** Vrai (et journalisé) si l'annuaire interdit de recevoir de ce partenaire. */
    private boolean refused(Peer peer) {
        Optional<String> refusal = authorization.refusal(peer);
        refusal.ifPresent(reason -> LOG.log(Level.WARNING, "Réception refusée : {0}", reason));
        return refusal.isPresent();
    }

    private void fail(InboundTransfer transfer, String reason) {
        InboundTransfer failed = transfer.failed(reason, clock.instant());
        inbound.saveTransfer(failed);
        LOG.log(Level.WARNING, "Transfert {0} de {1} en échec : {2}", transfer.transferId(), transfer.peerName(),
                reason);
        discardFiles(failed);
        sendAck(failed);
    }

    /** Écarte les paquets reçus d'un transfert en échec : une relance repartira de paquets neufs. */
    private void discardFiles(InboundTransfer transfer) {
        TransferAnnouncement a = messages.decodeAnnouncement(transfer.announcement()).orElseThrow();
        for (TransferAnnouncement.Part part : a.parts()) {
            for (InboundFile file : inbound.findFiles(transfer.peerName(), part.fileName())) {
                if (file.state() != InboundFile.State.DOWNLOADED) {
                    continue;
                }
                inbound.saveFile(file.with(InboundFile.State.FAILED, clock.instant()));
                try {
                    Files.deleteIfExists(file.file());
                } catch (IOException e) {
                    LOG.log(Level.WARNING, "Paquet écarté non supprimé : " + file.file(), e);
                }
            }
        }
    }

    private static String groupOf(String fileName) {
        Matcher m = FILE_NAME.matcher(fileName);
        return m.matches() ? m.group(1) : "";
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Dossier de travail non supprimé : " + dir, e);
        }
    }
}
