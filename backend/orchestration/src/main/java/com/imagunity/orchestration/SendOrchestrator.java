package com.imagunity.orchestration;

import com.imagunity.directory.SealedFiles;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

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
 * <p>Une instance renvoyée par le PACS pendant un transfert qui la contient ne repart que si son contenu a changé, dans
 * un nouveau transfert, une fois celui en cours terminé. La relance d'un transfert dont une instance est partie depuis
 * dans une autre version est refusée : elle remettrait l'ancienne chez le destinataire.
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
    private final StudyIntake intake;
    private final TransportPort transport;
    private final Outbox outbox;
    private final Executor executor;
    private final Clock clock;
    private final TransferMessages messages;
    private final PeerAuthorization authorization;
    private final PacketEncryption encryption;
    public SendOrchestrator(TransferRepository transfers, PeerRepository peers, StudyPackager packager,
                            TransportPort transport, Path outboxDir, Executor executor, Clock clock, PeerSecurity security) {
        this.authorization = security.authorization();
        this.encryption = security.encryption();
        this.messages = new TransferMessages(security.signer());
        this.transfers = transfers;
        this.peers = peers;
        this.transport = transport;
        this.outbox = new Outbox(outboxDir);
        this.executor = executor;
        this.clock = clock;
        this.intake = new StudyIntake(transfers, packager, outbox, clock, this::run, this::hand, this::fail);
    }

    /** S'abonne aux événements du transport et reprend les transferts interrompus. */
    public void start() {
        // Fin du traitement rendue au transport : un message qui n'a pas pu être traité sera remis de nouveau.
        transport.subscribe(event -> CompletableFuture.runAsync(() -> onTransportEvent(event), executor));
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
     * Relance un transfert en échec, sur le fil de l'orchestrateur ; ou un transfert annoncé dont l'accusé n'est pas
     * arrivé, s'il a été annoncé avant {@code announcedBefore} ({@code null} : non admis). L'annonce ou l'accusé a pu
     * se perdre (box arrêtée avant de les traiter) ; sans relance possible, le transfert resterait annoncé pour
     * toujours. La relance renvoie paquets et annonce : le destinataire qui a déjà restitué l'étude renvoie seulement
     * son accusé.
     *
     * @return le transfert relancé ; en échec avec {@link NoSuchElementException} si le transfert est inconnu,
     *         {@link RetryRefusedException} s'il ne peut pas être relancé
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
        intake.handle(study);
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
        TransferPart replaced = part.sealedAs(sealed, Files.size(sealed), LocalFiles.sha256(sealed));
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
        List<TransferAnnouncement.Part> parts = TransferAnnouncement.partsOf(transfers.parts(transfer.id()));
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
        if (supersededSince(transfer)) {
            throw new RetryRefusedException("Des images de ce transfert ont été envoyées depuis dans une autre "
                    + "version, que la relance remplacerait par l'ancienne : renvoyer l'étude depuis le PACS");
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

    /** Vrai si un transfert plus récent a empaqueté une autre version (ou une version inconnue) d'une instance. */
    private boolean supersededSince(Transfer transfer) {
        Map<String, String> sent = transfers.instances(transfer.id());
        return transfers.findByStudy(transfer.studyInstanceUid(), transfer.calledAet(), transfer.destination()).stream()
                .filter(t -> t.packageGroupId() != null && t.createdAt().isAfter(transfer.createdAt()))
                .flatMap(t -> transfers.instances(t.id()).entrySet().stream())
                .anyMatch(later -> sent.containsKey(later.getKey())
                        && (later.getValue() == null || !later.getValue().equals(sent.get(later.getKey()))));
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
        List<TransferAnnouncement.Part> parts = TransferAnnouncement.partsOf(transfers.parts(transfer.id()));
        if (!transfer.packageGroupId().equals(ack.packageGroupId())
                || !TransferMessages.partsDigest(transfer.packageGroupId(), parts).equals(ack.partsDigest())) {
            fail(transfer, "Accusé du destinataire incohérent : paquets différents de ceux envoyés");
            return;
        }
        discardFromRelays(transfer);
        if (ack.result() != TransferAck.Result.RESTORED) {
            fail(transfer, "Échec chez le destinataire : " + Reasons.clean(ack.reason()));
            return;
        }
        transfers.update(transfer.moveTo(TransferState.ACKNOWLEDGED, clock.instant()));
        LOG.log(Level.INFO, "Transfert {0} confirmé par {1} : {2} instance(s) restituée(s)", transfer.id(),
                transfer.destination(), ack.instances());
        outbox.clear(transfer);
        intake.sendCorrections(transfer);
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
                .filter(outbox::contains)
                .forEach(outbox::clear);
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

    private void fail(Transfer transfer, String rawReason) {
        // Motif venu souvent du relais ou d'une exception : sans caractère de contrôle, longueur bornée (la colonne
        // error_message en limite la taille ; trop long, l'enregistrement échouerait et le transfert resterait bloqué).
        String reason = Reasons.clean(rawReason);
        transfers.update(transfer.failed(reason, clock.instant()));
        LOG.log(Level.WARNING, "Transfert {0} en échec : {1}", transfer.id(), reason);
        intake.sendCorrections(transfer);
    }
}
