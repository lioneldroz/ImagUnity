package com.imagunity.transport.iu;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.protocol.Codec;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.file.IuFileClient;
import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.relay.RelayUrl;
import com.imagunity.transport.iu.relay.Retry;
import com.imagunity.transport.iu.relay.Threads;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fichiers envoyés : morceaux créés puis téléversés sur un ou plusieurs relais, description annoncée au destinataire,
 * reprise après un arrêt et retrait des relais. Chaque étape est enregistrée ({@link IuStore.Outgoing}).
 */
final class OutgoingFiles {

    private static final System.Logger LOG = System.getLogger(OutgoingFiles.class.getName());

    /** Avec plusieurs relais : patience pour créer les morceaux sur l'un d'eux avant de l'écarter de l'envoi. */
    static final Duration PICK_PATIENCE = Duration.ofSeconds(5);
    /** Relais écarté d'un envoi : essayé une seule fois par envoi pendant cette durée. */
    static final Duration UNREACHABLE_FOR = Duration.ofMinutes(1);

    /**
     * Envoyeurs de morceaux d'un relais, selon la patience voulue.
     *
     * @param patient patience habituelle : téléversement, retrait, relais unique
     * @param quick   patience courte ({@link #PICK_PATIENCE}) : choix des relais d'un envoi
     * @param once    un seul essai : relais écarté récemment, ou morceaux perdus (vérifiés de temps en temps)
     */
    private record Uploaders(IuFileUploader patient, IuFileUploader quick, IuFileUploader once) {
    }

    private final IuTransport.Settings settings;
    private final IuStore store;
    private final MessageSealer sealer;
    private final IuOutbox outbox;
    private final Transfers transfers;
    private final Listeners listeners;
    private final FileEvents events;
    private final Clock clock;
    private final IuLink link;
    /** Envoyeurs de morceaux de chaque relais. */
    private final Map<URI, Uploaders> uploaders = new LinkedHashMap<>();
    /** Relais écartés récemment, et jusqu'à quand. */
    private final Map<URI, Instant> unreachable = new ConcurrentHashMap<>();
    /** Envois simultanés. */
    private final Semaphore sending;
    /** Fichiers envoyés dont le retrait des relais a été demandé, à faire dès la fin de leur envoi. */
    private final Set<Long> discarding = ConcurrentHashMap.newKeySet();
    private final LostChunks lostChunks;
    private int fragmentSize = DescriptionFragment.SIZE;

    OutgoingFiles(IuTransport.Settings settings, IuStore store, MessageSealer sealer, IuOutbox outbox,
                  Transfers transfers, Listeners listeners, FileEvents events, UUID boxId,
                  HybridKeyPair identity, HttpClient http, Clock clock, Retry retry) {
        this.settings = settings;
        this.store = store;
        this.sealer = sealer;
        this.outbox = outbox;
        this.transfers = transfers;
        this.listeners = listeners;
        this.events = events;
        this.clock = clock;
        this.link = new IuLink(settings.stateDir());
        for (URI relay : settings.relays()) {
            IuFileClient client = new IuFileClient(relay, http, clock);
            uploaders.put(relay, new Uploaders(new IuFileUploader(client, boxId, identity, clock, retry),
                    new IuFileUploader(client, boxId, identity, clock, retry.withPatience(PICK_PATIENCE)),
                    new IuFileUploader(client, boxId, identity, clock, retry.withPatience(Duration.ZERO))));
        }
        // Équitable : les paquets partent dans l'ordre où ils sont confiés (les prioritaires d'abord).
        this.sending = new Semaphore(settings.parallel(), true);
        this.lostChunks = new LostChunks(store, state -> uploadersFor(state).map(Uploaders::once), this::resend, clock);
    }

    /** Reprend les envois interrompus par l'arrêt de la box. */
    void resume() {
        for (IuStore.Outgoing outgoing : store.outgoing()) {
            if (!outgoing.ended()) {
                launchUpload(outgoing);
            } else if (outgoing.failure() == null) {
                lostChunks.watch(outgoing.fileId());
            }
        }
    }

    /** Signale de nouveau les fichiers envoyés et les échecs non traités par l'orchestrateur ; rend leur nombre. */
    int catchUp() {
        List<IuStore.Outgoing> ended = store.outgoing().stream().filter(IuStore.Outgoing::ended).toList();
        for (IuStore.Outgoing outgoing : ended) {
            if (outgoing.failure() != null) {
                signalFailure(outgoing.fileId(), outgoing.failure());
            } else {
                events.emit(outgoing.fileId(),
                        new TransportEvent.FileSent(new PeerId(outgoing.peerId()), outgoing.fileId()));
            }
        }
        return ended.size();
    }

    /** Signale un envoi en échec ; il est oublié une fois l'échec traité. */
    private void signalFailure(long fileId, String reason) {
        events.emit(fileId, new TransportEvent.FileFailed(fileId, reason), () -> store.deleteOutgoing(fileId));
    }

    /** Oublie les envois terminés commencés avant {@code limit}. */
    void forgetBefore(Instant limit) {
        for (IuStore.Outgoing outgoing : store.outgoing()) {
            if (outgoing.ended() && outgoing.createdAt().isBefore(limit)
                    && !transfers.running(outgoing.fileId())) {
                store.deleteOutgoing(outgoing.fileId());
            }
        }
    }

    /**
     * Envoie un fichier à ce contact, en arrière-plan.
     *
     * @return l'identifiant du fichier, repris dans les événements
     */
    long send(PeerId peer, Path file) {
        if (!Files.isRegularFile(file)) {
            throw new TransportException("Fichier à envoyer introuvable : " + file);
        }
        UUID to = store.boxOf(peer);
        sealer.sendable(to);
        long fileId = store.nextId();
        IuStore.Outgoing outgoing = new IuStore.Outgoing(fileId, peer.value(), to, file.toAbsolutePath().toString(),
                null, false, clock.instant());
        store.save(outgoing);
        launchUpload(outgoing);
        return fileId;
    }

    private void launchUpload(IuStore.Outgoing outgoing) {
        transfers.launch(outgoing.fileId(), () -> upload(outgoing), () -> discardIfAsked(outgoing.fileId()));
    }

    private void upload(IuStore.Outgoing start) {
        IuStore.Outgoing outgoing = start;
        Path file = Path.of(outgoing.path());
        try {
            sending.acquire();
            // Rendu dès qu'une copie est complète : une copie qui traîne (relais en panne) ne retient pas les envois
            // suivants.
            AtomicBoolean held = new AtomicBoolean(true);
            Runnable release = () -> {
                if (held.compareAndSet(true, false)) {
                    sending.release();
                }
            };
            try {
                long size = Files.size(file);
                if (outgoing.state() == null) {
                    int chunkSize = link.chunkSize(size, settings.chunkSize());
                    LOG.log(Level.INFO, "Envoi IU-T {0} : morceaux de {1} Kio (débit estimé : {2})", outgoing.fileId(),
                            chunkSize / ChunkLayout.KIB, link.bytesPerSecond().isPresent()
                                    ? Math.round(link.bytesPerSecond().getAsDouble() / 1024) + " Kio/s" : "inconnu");
                    outgoing = outgoing.withAll(prepareCopies(file, chunkSize));
                    store.save(outgoing);
                }
                if (settings.early() && !outgoing.described()) {
                    announceFile(outgoing, true);
                    outgoing = outgoing.describedNow();
                    store.save(outgoing);
                }
                outgoing = new CopiesUpload(file, outgoing, release).run();
                if (!outgoing.described()) {
                    announceFile(outgoing, false);
                    events.emit(outgoing.fileId(),
                            new TransportEvent.FileSent(new PeerId(outgoing.peerId()), outgoing.fileId()));
                }
                store.save(outgoing.announcedNow());
                lostChunks.watch(outgoing.fileId());
            } finally {
                release.run();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) { // quelle que soit la panne, l'orchestrateur doit la connaître
            if (transfers.closed()) {
                return; // arrêt de la box : l'envoi reprendra au démarrage
            }
            LOG.log(Level.WARNING, "Envoi IU-T {0} en échec : {1}", outgoing.fileId(), e.getMessage());
            IuStore.Outgoing failed = store.outgoing(outgoing.fileId()).orElse(outgoing);
            failed.all().forEach(this::deleteCopy);
            String reason = Retry.reason(e);
            try {
                store.save(failed.failedNow(reason));
            } catch (RuntimeException disk) { // disque plein : l'échec est signalé quand même
                LOG.log(Level.WARNING, "Échec de l''envoi IU-T {0} non enregistré : {1}", outgoing.fileId(),
                        disk.getMessage());
            }
            signalFailure(outgoing.fileId(), reason);
        }
    }

    /**
     * Crée les morceaux sur {@link IuTransport.Settings#copies()} relais : le premier qui répond devient le principal
     * (les morceaux y sont calculés), les autres reçoivent une copie. Avec plusieurs relais, un relais injoignable est
     * vite écarté ({@link #PICK_PATIENCE}) ; si aucun ne répond, le premier est réessayé avec la patience habituelle.
     */
    List<IuFileUploader.UploadState> prepareCopies(Path file, int chunkSize) throws IOException {
        List<URI> relays = settings.relays();
        boolean several = relays.size() > 1;
        List<IuFileUploader.UploadState> copies = new ArrayList<>();
        for (URI relay : relays) {
            if (copies.size() >= settings.copies()) {
                break;
            }
            boolean down = unreachable.getOrDefault(relay, Instant.MIN).isAfter(clock.instant());
            Uploaders candidates = uploaders.get(relay);
            IuFileUploader uploader = !several ? candidates.patient() : down ? candidates.once() : candidates.quick();
            try {
                copies.add(copies.isEmpty() ? uploader.prepare(file, chunkSize, settings.ttl())
                        : uploader.prepareCopy(copies.getFirst()));
                unreachable.remove(relay);
            } catch (TransportException e) { // erreur du relais ; une IOException vient du paquet, elle remonte
                if (!several) {
                    throw e;
                }
                unreachable.put(relay, clock.instant().plus(UNREACHABLE_FOR));
                LOG.log(Level.WARNING, "Relais {0} écarté pour cet envoi : {1}", relay, e.getMessage());
            }
        }
        if (copies.isEmpty()) {
            copies.add(uploaders.get(relays.getFirst()).patient().prepare(file, chunkSize, settings.ttl()));
        }
        if (several) {
            LOG.log(Level.INFO, "Envoi copié sur {0} relais", copies.size());
        }
        return copies;
    }

    /**
     * Téléversement de toutes les copies d'un envoi, en parallèle. {@code FileSent} part dès qu'une copie est complète
     * (annonce anticipée), sinon après toutes ; une copie en échec est retirée de son relais et oubliée, l'envoi
     * n'échoue que si toutes échouent.
     */
    private final class CopiesUpload {

        private final Path file;
        private final IuStore.Outgoing outgoing;
        private final Runnable firstComplete;
        private final List<Copy> copies;
        // Partagés par les fils des copies, sous le verrou de cet objet.
        private boolean sent;
        private long reported;
        private RuntimeException lastFailure;

        /** @param firstComplete appelé dès qu'une copie est complète, puis à chaque autre */
        CopiesUpload(Path file, IuStore.Outgoing outgoing, Runnable firstComplete) {
            this.file = file;
            this.outgoing = outgoing;
            this.firstComplete = firstComplete;
            this.copies = outgoing.all().stream().map(Copy::new).toList();
            this.reported = copies.stream().mapToLong(copy -> copy.bytes).max().orElse(0);
        }

        /** Attend la fin de toutes les copies ; rend l'envoi avec celles qui sont complètes. */
        IuStore.Outgoing run() throws InterruptedException {
            List<Thread> threads = new ArrayList<>();
            for (Copy copy : copies) {
                Optional<IuFileUploader> uploader = uploaderFor(copy.state);
                if (uploader.isEmpty()) {
                    LOG.log(Level.WARNING, "Relais {0} retiré de la configuration : copie abandonnée",
                            copy.state.relay());
                    synchronized (this) {
                        copy.failed = true;
                    }
                    continue;
                }
                threads.add(Thread.ofVirtual().name("iu-copie-" + copies.indexOf(copy))
                        .start(() -> copy.upload(uploader.get())));
            }
            try {
                for (Thread thread : threads) {
                    thread.join();
                }
            } catch (InterruptedException e) {
                Threads.stop(threads, Threads.STOP_WAIT); // arrêt de la box : les copies aussi
                throw e;
            }
            if (transfers.closed()) {
                throw new InterruptedException("arrêt de la box");
            }
            synchronized (this) {
                IuStore.Outgoing complete = current();
                if (complete.all().isEmpty()) {
                    throw lastFailure != null ? lastFailure : new TransportException("Aucun relais disponible");
                }
                return complete;
            }
        }

        /** L'envoi avec ses copies encore valables ; à appeler sous le verrou. */
        private IuStore.Outgoing current() {
            return outgoing.withAll(copies.stream().filter(copy -> !copy.failed).map(copy -> copy.state).toList());
        }

        /** Une copie, sur un relais. */
        private final class Copy {

            private IuFileUploader.UploadState state;
            private boolean failed;
            private long bytes;

            Copy(IuFileUploader.UploadState state) {
                this.state = state;
                this.bytes = state.uploadedBytes();
            }

            void upload(IuFileUploader uploader) {
                long[] lastAt = {System.nanoTime()};
                try {
                    uploader.uploadChunks(file, state, this::uploaded, total -> {
                        long now = System.nanoTime();
                        progressed(total, Duration.ofNanos(now - lastAt[0]));
                        lastAt[0] = now;
                    });
                    completed();
                } catch (IOException | RuntimeException e) { // sinon la copie, inachevée, passerait pour complète
                    if (!transfers.closed()) {
                        failed(e);
                    }
                }
            }

            private void uploaded(IuFileUploader.UploadState updated, int chunk) {
                synchronized (CopiesUpload.this) {
                    state = updated;
                    store.markUploaded(outgoing.fileId(), updated.relay(), chunk);
                }
            }

            private void progressed(long total, Duration elapsed) {
                synchronized (CopiesUpload.this) {
                    link.record(total - bytes, elapsed, clock.instant());
                    bytes = total;
                    // Avancement de la copie la plus avancée : il ne recule pas, et continue si une autre échoue.
                    if (total > reported) {
                        reported = total;
                        listeners.emit(new TransportEvent.FileProgress(outgoing.fileId(),
                                TransportEvent.Direction.SENDING, total, state.size()));
                    }
                }
            }

            private void completed() {
                boolean first;
                synchronized (CopiesUpload.this) {
                    store.save(current());
                    first = outgoing.described() && !sent;
                    sent = true;
                }
                firstComplete.run();
                if (first) {
                    events.emit(outgoing.fileId(),
                            new TransportEvent.FileSent(new PeerId(outgoing.peerId()), outgoing.fileId()));
                }
            }

            private void failed(Exception e) {
                LOG.log(Level.WARNING, "Copie de l''envoi IU-T {0} sur {1} en échec : {2}", outgoing.fileId(),
                        state.relay(), Retry.reason(e));
                deleteCopy(state);
                synchronized (CopiesUpload.this) {
                    failed = true;
                    lastFailure = e instanceof RuntimeException r ? r : new TransportException(Retry.reason(e), e);
                    store.save(current());
                }
            }
        }
    }

    /** Renvoie les morceaux que leurs relais ont perdus ; en échec, la prochaine vérification recommencera. */
    private void resend(IuStore.Outgoing outgoing, List<IuFileUploader.UploadState> lost) {
        transfers.launch(outgoing.fileId(), () -> {
            try {
                sending.acquire();
                try {
                    for (IuFileUploader.UploadState copy : lost) {
                        uploadersFor(copy).orElseThrow().once().uploadChunks(Path.of(outgoing.path()), copy,
                                (state, chunk) -> { }, total -> { });
                        LOG.log(Level.INFO, "Envoi IU-T {0} : morceaux perdus renvoyés à {1}", outgoing.fileId(),
                                copy.relay());
                    }
                } finally {
                    sending.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.WARNING, "Envoi IU-T {0} : morceaux perdus pas encore renvoyés : {1}",
                        outgoing.fileId(), Retry.reason(e));
            }
        }, () -> discardIfAsked(outgoing.fileId()));
    }

    private Optional<IuFileUploader> uploaderFor(IuFileUploader.UploadState state) {
        return uploadersFor(state).map(Uploaders::patient);
    }

    private Optional<Uploaders> uploadersFor(IuFileUploader.UploadState state) {
        return Optional.ofNullable(uploaders.get(RelayUrl.normalize(URI.create(state.relay()))));
    }

    /** Retire une copie de son relais (au mieux). */
    private void deleteCopy(IuFileUploader.UploadState state) {
        uploaderFor(state).ifPresent(uploader -> uploader.delete(state));
    }

    /**
     * Envoie la description au destinataire, en fragments.
     *
     * @param early avant la fin du téléversement : en cas d'échec de l'envoi, les morceaux sont retirés du relais et
     *              le destinataire, qui les attendait, reçoit un refus définitif
     */
    private void announceFile(IuStore.Outgoing outgoing, boolean early) {
        String json = IuFileUploader.description(outgoing.all(), early).toJson();
        int parts = DescriptionFragment.count(json.length(), fragmentSize);
        if (parts > DescriptionFragment.MAX_PARTS) {
            throw new TransportException("Description du fichier trop longue (" + parts + " fragments)");
        }
        String transferId = outgoing.state().transferId();
        for (DescriptionFragment fragment : DescriptionFragment.split(transferId, json, fragmentSize)) {
            outbox.enqueue(outgoing.boxId(), sealer.seal(outgoing.boxId(), IuTransport.FILE,
                    Codec.json().writeValueAsString(fragment)));
        }
    }

    /** Retire des relais un fichier envoyé, et oublie son état. */
    void discard(long fileId) {
        // Retenu même si le fichier est encore en cours d'envoi (une copie lente sur un autre relais, après l'annonce
        // anticipée) : le retrait est alors fait dès la fin de l'envoi, au lieu d'être oublié.
        discarding.add(fileId);
        lostChunks.forget(fileId);
        launchDiscard(fileId);
    }

    /** Retrait demandé pendant un travail sur ce fichier. */
    private void discardIfAsked(long fileId) {
        if (discarding.contains(fileId)) {
            launchDiscard(fileId);
        }
    }

    private void launchDiscard(long fileId) {
        if (store.outgoing(fileId).isEmpty()) {
            discarding.remove(fileId);
            return;
        }
        transfers.launch(fileId, () -> {
            discarding.remove(fileId);
            store.outgoing(fileId).ifPresent(outgoing -> {
                outgoing.all().forEach(this::deleteCopy);
                store.deleteOutgoing(fileId);
            });
        }, () -> discardIfAsked(fileId));
    }

    /** Fichiers envoyés dont les morceaux sont encore à surveiller. */
    LostChunks lostChunks() {
        return lostChunks;
    }

    /** Pour les tests : débit estimé de la liaison. */
    IuLink link() {
        return link;
    }

    /** Pour les tests : fragments plus courts. */
    void fragmentSize(int size) {
        this.fragmentSize = size;
    }

    /** Pour les tests : relais écartés récemment. */
    Set<URI> setAside() {
        return Set.copyOf(unreachable.keySet());
    }
}
