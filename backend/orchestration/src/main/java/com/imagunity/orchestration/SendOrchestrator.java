package com.imagunity.orchestration;

import com.imagunity.directory.SealedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.packaging.PackagePart;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

/**
 * Orchestrateur côté émetteur : fait avancer chaque transfert dans sa machine à états.
 *
 * <pre>
 * RECEIVED ──empaquetage──► PACKAGED ──paquets confiés au transport, annonce──────────────► ANNOUNCED
 *     │                         │                                                           │
 *     │                         └──dépôt fini avant l'annonce──► UPLOADED ──annonce─────────┤
 *     │                                                                                     │
 *     │                                accusé « restitué » du destinataire ─────────────────┴──► ACKNOWLEDGED
 *     └───────────────────── échec, ou accusé « en échec » ──────────────────────────────────────► FAILED
 * </pre>
 *
 * <p>L'annonce part dès que tous les paquets sont confiés au transport, sans attendre la fin de leur dépôt : le
 * destinataire restitue chaque paquet dès son arrivée. {@code UPLOADED} ne sert que si le dépôt se termine alors que
 * l'annonce n'est pas encore partie (reprise après un redémarrage, par exemple).
 *
 * <p>L'accusé n'est retenu que s'il vient du partenaire destinataire du transfert, pour un transfert annoncé, et
 * si l'empreinte des paquets qu'il porte est celle des paquets déposés. Un accusé « restitué » vide le dossier
 * d'envoi du transfert ; après un accusé « en échec », les paquets sont gardés. Dans les deux cas, le destinataire
 * en a fini avec les paquets déposés : ils sont retirés des relais (une relance les redépose).
 *
 * <p>Avec l'annuaire, chaque paquet est chiffré pour la box destinataire ({@link PacketEncryption}) au moment d'être
 * confié au transport : l'annonce porte la taille et l'empreinte du paquet chiffré. Une relance renvoie les paquets
 * déjà chiffrés ; un paquet resté en clair (destinataire sans clés de chiffrement lors de l'essai précédent) est
 * chiffré à la relance.
 *
 * <p>Un transfert {@code FAILED} empaqueté peut être {@link #retry relancé} : ses paquets, gardés dans le dossier
 * d'envoi, sont de nouveau confiés au transport ({@code FAILED → PACKAGED}), puis annoncés.
 *
 * <p>Chaque étape est enregistrée avant de passer à la suivante. Au démarrage, {@link #start()}
 * reprend les transferts {@code PACKAGED} (paquets pas encore confiés au transport) et
 * {@code UPLOADED} (annonce pas encore envoyée), et finit de vider le dossier d'envoi des transferts
 * {@code ACKNOWLEDGED}. Un transfert {@code RECEIVED} reprend quand l'entrée
 * DICOM signale à nouveau l'étude, dont les fichiers sont restés dans le dossier de réception.
 *
 * <p>Toutes les étapes s'exécutent sur l'{@link Executor} fourni, prévu à un seul fil : les
 * transferts n'ont pas besoin de verrou et les événements du transport sont traités dans l'ordre.
 */
public final class SendOrchestrator {

    private static final System.Logger LOG = System.getLogger(SendOrchestrator.class.getName());

    private final TransferRepository transfers;
    private final PeerRepository peers;
    private final StudyPackager packager;
    private final TransportPort transport;
    private final Path outboxDir;
    private final Executor executor;
    private final Clock clock;
    private final TransferMessages messages;
    private final PeerAuthorization authorization;
    private final PacketEncryption encryption;

    public SendOrchestrator(TransferRepository transfers, PeerRepository peers, StudyPackager packager,
                            TransportPort transport, Path outboxDir, Executor executor, Clock clock) {
        this(transfers, peers, packager, transport, outboxDir, executor, clock, PeerAuthorization.allowAll());
    }

    public SendOrchestrator(TransferRepository transfers, PeerRepository peers, StudyPackager packager,
                            TransportPort transport, Path outboxDir, Executor executor, Clock clock,
                            PeerAuthorization authorization) {
        this(transfers, peers, packager, transport, outboxDir, executor, clock, authorization, null);
    }

    /**
     * @param authorization décide si l'on peut envoyer au partenaire (annuaire)
     * @param signer        signe les annonces et vérifie les accusés ({@code null} : messages non signés)
     */
    public SendOrchestrator(TransferRepository transfers, PeerRepository peers, StudyPackager packager,
                            TransportPort transport, Path outboxDir, Executor executor, Clock clock,
                            PeerAuthorization authorization, MessageSigner signer) {
        this(transfers, peers, packager, transport, outboxDir, executor, clock, authorization, signer,
                PacketEncryption.none());
    }

    /**
     * @param encryption chiffre les paquets pour la box destinataire, au moment de les confier au transport
     */
    public SendOrchestrator(TransferRepository transfers, PeerRepository peers, StudyPackager packager,
                            TransportPort transport, Path outboxDir, Executor executor, Clock clock,
                            PeerAuthorization authorization, MessageSigner signer, PacketEncryption encryption) {
        this.authorization = authorization;
        this.encryption = encryption;
        this.messages = new TransferMessages(signer);
        this.transfers = transfers;
        this.peers = peers;
        this.packager = packager;
        this.transport = transport;
        this.outboxDir = outboxDir;
        this.executor = executor;
        this.clock = clock;
    }

    /** S'abonne aux événements du transport et reprend les transferts interrompus. */
    public void start() {
        transport.addListener(event -> run(() -> onTransportEvent(event)));
        run(this::recover);
    }

    /**
     * Prend en charge une étude complète reçue du PACS local.
     *
     * @return fin de la prise en charge ; en échec si une erreur inattendue (base indisponible…) l'a interrompue :
     *         l'étude est alors à confier de nouveau. Un transfert passé en échec, suivi dans la console, n'en est
     *         pas une.
     */
    public CompletableFuture<Void> submit(ReceivedStudy study) {
        return CompletableFuture.runAsync(() -> handleStudy(study), executor);
    }

    /**
     * Relance un transfert en échec, sur le fil de l'orchestrateur.
     *
     * @return le transfert relancé ; en échec avec {@link java.util.NoSuchElementException} si le transfert est
     *         inconnu, {@link RetryRefusedException} s'il ne peut pas être relancé
     */
    public CompletableFuture<Transfer> retry(UUID id) {
        return retry(id, null);
    }

    /**
     * Comme {@link #retry(UUID)}, en admettant aussi un transfert annoncé dont l'accusé n'est pas arrivé : annoncé
     * avant {@code announcedBefore} ({@code null} : non admis). L'annonce ou l'accusé a pu se perdre (box arrêtée
     * avant de les traiter) ; sans relance possible, le transfert resterait annoncé pour toujours. La relance renvoie
     * paquets et annonce : le destinataire qui a déjà restitué l'étude renvoie seulement son accusé.
     */
    public CompletableFuture<Transfer> retry(UUID id, Instant announcedBefore) {
        CompletableFuture<Transfer> result = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                result.complete(doRetry(id, announcedBefore));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private void run(Runnable step) {
        executor.execute(() -> {
            try {
                step.run();
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, "Étape de l'orchestrateur en échec", e);
            }
        });
    }

    // --- Étapes ---

    void handleStudy(ReceivedStudy study) {
        List<Transfer> active = transfers.findActive(study.studyInstanceUid(), study.calledAet(),
                study.destination());
        // Instances déjà empaquetées dans un transfert en cours : restes de réception (arrêt de la box juste après
        // l'empaquetage), à supprimer. Les autres, par exemple une série arrivée après l'empaquetage de l'étude,
        // partent dans un nouveau transfert : elles ne sont jamais supprimées sans avoir été envoyées.
        // Un transfert encore RECEIVED n'est pas empaqueté, même si ses instances sont déjà enregistrées (arrêt entre
        // l'enregistrement des instances et le passage à PACKAGED) : ses instances sont à empaqueter, pas à supprimer.
        Set<String> packaged = new java.util.HashSet<>();
        active.stream().filter(t -> t.state() != TransferState.RECEIVED)
                .forEach(t -> packaged.addAll(transfers.instances(t.id())));
        List<ReceivedInstance> leftovers = study.instances().stream()
                .filter(i -> packaged.contains(i.sopInstanceUid())).toList();
        if (!leftovers.isEmpty()) {
            LOG.log(Level.INFO, "Étude déjà prise en charge par le transfert {0} : {1} instance(s) déjà empaquetée(s) "
                    + "supprimée(s)", active.getFirst().id(), leftovers.size());
            releaseIncoming(withInstances(study, leftovers));
            if (leftovers.size() == study.instances().size()) {
                return;
            }
            study = withInstances(study, study.instances().stream()
                    .filter(i -> !packaged.contains(i.sopInstanceUid())).toList());
        }
        study = withoutInstancesTakenMeanwhile(study);
        if (study.instances().isEmpty()) {
            return;
        }
        Optional<Transfer> pending = active.stream().filter(t -> t.state() == TransferState.RECEIVED).findFirst();
        Transfer transfer;
        if (pending.isPresent()) {
            transfer = pending.get(); // reprise après redémarrage
            LOG.log(Level.INFO, "Transfert {0} repris", transfer.id());
        } else {
            transfer = Transfer.received(study.studyInstanceUid(), study.calledAet(), study.destination(),
                    study.totalSize(), clock.instant());
            transfers.create(transfer);
            LOG.log(Level.INFO, active.isEmpty() ? "Transfert {0} créé pour {1}"
                    : "Transfert {0} créé pour {1} : instances reçues après l''empaquetage de l''étude",
                    transfer.id(), transfer.destination());
        }
        packageStudy(transfer, study);
    }

    /**
     * Retire les instances dont le fichier a été pris par un transfert précédent : renvoyées par le PACS pendant
     * l'empaquetage de l'étude, elles ont été rangées sous le même nom, puis supprimées avec les autres. Gardées, elles
     * feraient échouer l'empaquetage des nouvelles. Un fichier absent sans avoir été empaqueté est une perte : il est
     * laissé, pour que le transfert échoue et que cela se voie.
     */
    private ReceivedStudy withoutInstancesTakenMeanwhile(ReceivedStudy study) {
        if (study.instances().stream().allMatch(i -> Files.exists(i.file()))) {
            return study;
        }
        Set<String> packaged = transfers.packagedInstances(study.studyInstanceUid(), study.calledAet(),
                study.destination());
        List<ReceivedInstance> kept = study.instances().stream()
                .filter(i -> Files.exists(i.file()) || !packaged.contains(i.sopInstanceUid())).toList();
        if (kept.size() < study.instances().size()) {
            LOG.log(Level.WARNING, "Étude pour {0} : {1} instance(s) renvoyée(s) pendant l''empaquetage, déjà prise(s) "
                    + "par un transfert précédent : ignorée(s)", study.destination(),
                    study.instances().size() - kept.size());
        }
        return withInstances(study, kept);
    }

    private static ReceivedStudy withInstances(ReceivedStudy study, List<ReceivedInstance> instances) {
        return new ReceivedStudy(study.studyInstanceUid(), study.calledAet(), study.destination(), study.callingAets(),
                instances, study.firstReceivedAt(), study.lastReceivedAt());
    }

    private void packageStudy(Transfer transfer, ReceivedStudy study) {
        List<PackagePart> parts;
        try {
            parts = packager.pack(study, outboxOf(transfer));
        } catch (IOException | RuntimeException e) {
            fail(transfer, "Empaquetage impossible : " + e.getMessage());
            return;
        }
        List<TransferPart> transferParts = parts.stream()
                .map(p -> new TransferPart(transfer.id(), p.index(), p.count(), p.file(), p.size(), p.sha256(),
                        null, false))
                .toList();
        transfers.saveParts(transfer.id(), transferParts);
        transfers.saveInstances(transfer.id(), study.instances().stream().map(ReceivedInstance::sopInstanceUid)
                .collect(java.util.stream.Collectors.toSet()));
        Transfer packaged = transfer.packaged(parts.getFirst().manifest().packageGroupId(), parts.size(),
                clock.instant());
        transfers.update(packaged);
        releaseIncoming(study);
        hand(packaged);
    }

    /**
     * Chiffre pour le destinataire, puis confie au transport, les paquets qui ne l'ont pas encore été ; une fois tous
     * confiés, annonce le transfert sans attendre la fin du dépôt : le destinataire restitue chaque paquet dès qu'il
     * l'a reçu (les séries prioritaires d'abord).
     */
    private void hand(Transfer transfer) {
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
                fail(transfer, "Chiffrement du " + label + " impossible : " + e.getMessage());
                return;
            }
            try {
                long fileId = transport.sendFile(new PeerId(peer.get().transportPeerId()), part.file());
                transfers.updatePart(part.handedOver(fileId));
            } catch (RuntimeException e) {
                // TransportException, mais aussi état du transport non enregistré (disque plein, fichier verrouillé) :
                // non rattrapée, elle laisserait le transfert « empaqueté » sans nouvel essai avant un redémarrage.
                fail(transfer, "Envoi du " + label + " impossible : " + e.getMessage());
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
        TransferPart replaced = part.sealedAs(sealed, Files.size(sealed), ReceiveOrchestrator.sha256(sealed));
        transfers.updatePart(replaced);
        transfers.sync();
        Files.delete(part.file());
        return replaced;
    }

    private void completeUploadIfDone(Transfer transfer) {
        List<TransferPart> parts = transfers.parts(transfer.id());
        if (parts.isEmpty() || !parts.stream().allMatch(TransferPart::uploaded)) {
            return;
        }
        Transfer uploaded = transfer.moveTo(TransferState.UPLOADED, clock.instant());
        transfers.update(uploaded);
        announce(uploaded);
    }

    private void announce(Transfer transfer) {
        Optional<PeerId> peer = peerOf(transfer).map(p -> new PeerId(p.transportPeerId()));
        if (peer.isEmpty()) {
            return;
        }
        List<TransferAnnouncement.Part> parts = transfers.parts(transfer.id()).stream()
                .map(p -> new TransferAnnouncement.Part(p.index(), p.count(), p.file().getFileName().toString(),
                        p.size(), p.sha256()))
                .toList();
        TransferAnnouncement announcement = new TransferAnnouncement(transfer.id(), transfer.packageGroupId(),
                transfer.studyInstanceUid(), parts, clock.instant());
        try {
            transport.sendMessage(peer.get(), messages.encode(announcement));
        } catch (RuntimeException e) { // comme pour l'envoi d'un paquet
            fail(transfer, "Annonce impossible : " + e.getMessage());
            return;
        }
        transfers.update(transfer.moveTo(TransferState.ANNOUNCED, clock.instant()));
        LOG.log(Level.INFO, "Transfert {0} annoncé à {1} ({2} paquet(s))", transfer.id(), transfer.destination(),
                parts.size());
    }

    Transfer doRetry(UUID id) {
        return doRetry(id, null);
    }

    Transfer doRetry(UUID id, Instant announcedBefore) {
        Transfer transfer = transfers.find(id)
                .orElseThrow(() -> new NoSuchElementException("Transfert inconnu : " + id));
        boolean unacknowledged = transfer.state() == TransferState.ANNOUNCED && announcedBefore != null
                && transfer.updatedAt().isBefore(announcedBefore);
        if (transfer.state() != TransferState.FAILED && !unacknowledged) {
            throw new RetryRefusedException(transfer.state() == TransferState.ANNOUNCED
                    ? "Transfert annoncé : il ne se relance qu'une fois son accusé en retard"
                    : "Seul un transfert en échec peut être relancé (état : " + transfer.state() + ")");
        }
        List<TransferPart> parts = transfers.parts(id);
        if (transfer.packageGroupId() == null || parts.isEmpty()) {
            throw new RetryRefusedException("Échec avant l'empaquetage : renvoyer l'étude depuis le PACS");
        }
        for (TransferPart part : parts) {
            if (!Files.isRegularFile(part.file())) {
                throw new RetryRefusedException("Paquet " + part.index() + "/" + part.count()
                        + " absent du dossier d'envoi : renvoyer l'étude depuis le PACS");
            }
        }
        if (unacknowledged) {
            transfer = transfer.failed("Accusé du destinataire jamais reçu : relancé", clock.instant());
            transfers.update(transfer);
        }
        parts.forEach(p -> transfers.updatePart(p.reset()));
        Transfer packaged = transfer.moveTo(TransferState.PACKAGED, clock.instant());
        transfers.update(packaged);
        LOG.log(Level.INFO, "Transfert {0} relancé vers {1}", id, transfer.destination());
        hand(packaged);
        return transfers.find(id).orElseThrow();
    }

    void onTransportEvent(TransportEvent event) {
        switch (event) {
            case TransportEvent.FileSent sent -> transfers.findPartByTransportFileId(sent.fileId()).ifPresent(part -> {
                if (!part.uploaded()) {
                    transfers.updatePart(part.markUploaded());
                }
                transfers.find(part.transferId())
                        .filter(t -> t.state() == TransferState.PACKAGED)
                        .ifPresent(this::completeUploadIfDone);
            });
            case TransportEvent.FileFailed failed -> transfers.findPartByTransportFileId(failed.fileId())
                    .flatMap(part -> transfers.find(part.transferId()))
                    .filter(t -> !t.state().isTerminal())
                    .ifPresent(t -> fail(t, "Transport : " + failed.reason()));
            case TransportEvent.MessageReceived message -> peers.findByTransportPeerId(message.peer().value())
                    .ifPresent(peer -> messages.receiveAck(peer, message.text()).ifPresent(ack -> onAck(peer, ack)));
            default -> {
                // Les autres événements (réception, appairage, annonces) concernent d'autres composants.
            }
        }
    }

    private void onAck(Peer peer, TransferAck ack) {
        Optional<Transfer> found = ack.transferId() == null ? Optional.empty() : transfers.find(ack.transferId());
        if (found.isEmpty() || !found.get().destination().equals(peer.name())) {
            LOG.log(Level.WARNING, "Accusé de {0} pour un transfert qui ne lui est pas destiné : ignoré",
                    peer.name());
            return;
        }
        Transfer transfer = found.get();
        if (transfer.state() != TransferState.ANNOUNCED) {
            LOG.log(Level.INFO, "Accusé du transfert {0} ignoré : transfert {1}", transfer.id(), transfer.state());
            return;
        }
        List<TransferAnnouncement.Part> parts = transfers.parts(transfer.id()).stream()
                .map(p -> new TransferAnnouncement.Part(p.index(), p.count(), p.file().getFileName().toString(),
                        p.size(), p.sha256()))
                .toList();
        if (!transfer.packageGroupId().equals(ack.packageGroupId())
                || !TransferMessages.partsDigest(transfer.packageGroupId(), parts).equals(ack.partsDigest())) {
            fail(transfer, "Accusé du destinataire incohérent : paquets différents de ceux envoyés");
            return;
        }
        discardFromRelays(transfer);
        if (ack.result() != TransferAck.Result.RESTORED) {
            fail(transfer, "Échec chez le destinataire : " + sanitize(ack.reason()));
            return;
        }
        transfers.update(transfer.moveTo(TransferState.ACKNOWLEDGED, clock.instant()));
        LOG.log(Level.INFO, "Transfert {0} confirmé par {1} : {2} instance(s) restituée(s)", transfer.id(),
                transfer.destination(), ack.instances());
        deleteOutbox(transfer);
    }

    /** Retire des relais les paquets déposés ; un échec n'est que journalisé (ils expireront d'eux-mêmes). */
    private void discardFromRelays(Transfer transfer) {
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

    /** Cause d'échec venue du partenaire : bornée et sans caractère de contrôle avant d'être enregistrée. */
    static String sanitize(String reason) {
        if (reason == null || reason.isBlank()) {
            return "cause non précisée";
        }
        String clean = reason.replaceAll("\\p{Cntrl}", " ").strip();
        return clean.length() <= TransferAck.MAX_REASON ? clean : clean.substring(0, TransferAck.MAX_REASON);
    }

    void recover() {
        List<Transfer> packaged = transfers.findByStates(Set.of(TransferState.PACKAGED));
        List<Transfer> uploaded = transfers.findByStates(Set.of(TransferState.UPLOADED));
        int received = transfers.findByStates(Set.of(TransferState.RECEIVED)).size();
        if (!packaged.isEmpty() || !uploaded.isEmpty() || received > 0) {
            LOG.log(Level.INFO, "Reprise : {0} transfert(s) à déposer, {1} à annoncer, {2} en attente de l''entrée DICOM",
                    packaged.size(), uploaded.size(), received);
        }
        packaged.forEach(this::hand);
        uploaded.forEach(this::announce);
        transfers.findByStates(Set.of(TransferState.ACKNOWLEDGED)).stream()
                .filter(t -> Files.exists(outboxOf(t)))
                .forEach(this::deleteOutbox);
    }

    // --- Outils ---

    private Optional<Peer> peerOf(Transfer transfer) {
        Optional<Peer> peer = peers.findByName(transfer.destination());
        if (peer.isEmpty()) {
            fail(transfer, "Partenaire non appairé : " + transfer.destination());
            return Optional.empty();
        }
        Optional<String> refusal = authorization.refusal(peer.get());
        if (refusal.isPresent()) {
            fail(transfer, refusal.get());
            return Optional.empty();
        }
        return peer;
    }

    private Path outboxOf(Transfer transfer) {
        return outboxDir.resolve(transfer.id().toString());
    }

    /** Supprime le dossier d'envoi d'un transfert confirmé (ses paquets ne servent plus). */
    private void deleteOutbox(Transfer transfer) {
        Path dir = outboxOf(transfer);
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (NoSuchFileException e) {
            // déjà supprimé
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Dossier d'envoi non supprimé : " + dir, e);
        }
    }

    private void fail(Transfer transfer, String rawReason) {
        // Motif venu souvent du relais ou d'une exception : sans caractère de contrôle, longueur bornée (la colonne
        // error_message en limite la taille ; trop long, l'enregistrement échouerait et le transfert resterait bloqué).
        String reason = sanitize(rawReason);
        transfers.update(transfer.failed(reason, clock.instant()));
        LOG.log(Level.WARNING, "Transfert {0} en échec : {1}", transfer.id(), reason);
    }

    /**
     * Supprime les instances reçues, une fois sûr que la base a gardé leur empaquetage : après un arrêt brutal, elle
     * pourrait sinon l'avoir oublié alors que les instances n'existent plus. Dans le doute, elles sont gardées : au
     * prochain démarrage, elles seront reconnues comme déjà empaquetées et supprimées.
     */
    private void releaseIncoming(ReceivedStudy study) {
        try {
            transfers.sync();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Base non forcée sur le disque : instances reçues gardées jusqu'au prochain démarrage",
                    e);
            return;
        }
        deleteIncoming(study);
    }

    /** Supprime les instances reçues (désormais dans les paquets), puis les dossiers devenus vides. */
    private static void deleteIncoming(ReceivedStudy study) {
        Set<Path> seriesDirs = new LinkedHashSet<>();
        Set<Path> studyDirs = new LinkedHashSet<>();
        for (ReceivedInstance instance : study.instances()) {
            try {
                Files.deleteIfExists(instance.file());
            } catch (IOException e) {
                LOG.log(Level.WARNING, "Fichier de réception non supprimé : " + instance.file(), e);
            }
            Path series = instance.file().getParent();
            if (series != null) {
                seriesDirs.add(series);
                if (series.getParent() != null) {
                    studyDirs.add(series.getParent());
                }
            }
        }
        // Les séries d'abord : le dossier d'une étude n'est vide qu'une fois toutes ses séries supprimées.
        List<Path> dirs = new java.util.ArrayList<>(seriesDirs);
        dirs.addAll(studyDirs);
        for (Path dir : dirs) {
            try {
                Files.delete(dir);
            } catch (DirectoryNotEmptyException | NoSuchFileException e) {
                // encore utilisé par une autre étude ou série, ou déjà supprimé
            } catch (IOException e) {
                LOG.log(Level.DEBUG, "Dossier de réception non supprimé : " + dir, e);
            }
        }
    }
}
