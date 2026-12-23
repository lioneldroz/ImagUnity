package com.imagunity.transport.iu;

import com.imagunity.protocol.Codec;
import com.imagunity.protocol.FileDescription;
import com.imagunity.protocol.ProtocolException;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.file.IuFileDownloader;
import com.imagunity.transport.iu.relay.RelayUrl;
import com.imagunity.transport.iu.relay.Retry;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fichiers reçus : descriptions rassemblées et vérifiées, propositions à l'orchestrateur, téléchargements et leur
 * reprise. Chaque étape est enregistrée ({@link IuStore.Incoming}).
 */
final class IncomingFiles {

    private static final System.Logger LOG = System.getLogger(IncomingFiles.class.getName());

    /** Descriptions incomplètes admises en même temps pour un pair, et leur durée de vie. */
    static final int MAX_COLLECTING = 64;
    static final Duration COLLECTING_FOR = Duration.ofHours(1);

    private final IuTransport.Settings settings;
    private final IuStore store;
    private final IuDirectory directory;
    private final Transfers transfers;
    private final Listeners listeners;
    private final FileEvents events;
    private final Clock clock;
    private final IuFileDownloader downloader;
    /** Pour un fichier annoncé tôt : un morceau pas encore téléversé est attendu jusqu'à l'expiration du fichier. */
    private final IuFileDownloader patientDownloader;
    /**
     * Réceptions simultanées : séparées des envois, un pair qui fait attendre ne bloque pas les envois de la box. Il ne
     * bloque pas non plus les autres réceptions : la sienne rend sa place tant que les morceaux n'arrivent pas.
     */
    private final Places receptions;
    /** Offres que l'orchestrateur n'a pas pu traiter ; après un redémarrage, {@link #catchUp} refait toutes les offres. */
    private final Set<Long> unhandledOffers = ConcurrentHashMap.newKeySet();

    IncomingFiles(IuTransport.Settings settings, IuStore store, IuDirectory directory, Transfers transfers,
                  Listeners listeners, FileEvents events, HttpClient http, Clock clock, Retry retry) {
        this.settings = settings;
        this.store = store;
        this.directory = directory;
        this.transfers = transfers;
        this.listeners = listeners;
        this.events = events;
        this.clock = clock;
        this.downloader = new IuFileDownloader(http, clock, retry);
        this.patientDownloader = new IuFileDownloader(http, clock, retry.withPatience(settings.ttl()));
        this.receptions = new Places(settings.parallel());
    }

    /** Reprend les téléchargements interrompus par l'arrêt de la box. */
    void resume() {
        for (IuStore.Incoming incoming : store.incoming()) {
            if (incoming.status() == IuStore.Status.DOWNLOADING) {
                transfers.launch(incoming.fileId(), () -> download(incoming));
            }
        }
    }

    /** Signale de nouveau les fichiers proposés, reçus ou en échec ; rend leur nombre. */
    int catchUp() {
        int replayed = 0;
        for (IuStore.Incoming incoming : store.incoming()) {
            PeerId peer = new PeerId(incoming.peerId());
            if (incoming.status() == IuStore.Status.OFFERED) {
                offer(incoming);
                replayed++;
            } else if (incoming.status() == IuStore.Status.RECEIVED) {
                events.emit(incoming.fileId(),
                        new TransportEvent.FileReceived(peer, incoming.fileId(), Path.of(incoming.target())));
                replayed++;
            } else if (incoming.status() == IuStore.Status.FAILED) {
                events.emit(incoming.fileId(), new TransportEvent.FileFailed(incoming.fileId(),
                        "réception en échec avant le redémarrage de la box"));
                replayed++;
            }
        }
        return replayed;
    }

    /** Propose un fichier à l'orchestrateur ; s'il ne peut pas le traiter, l'offre sera refaite. */
    private void offer(IuStore.Incoming offered) {
        FileDescription description = FileDescription.fromJson(offered.description());
        listeners.emit(new TransportEvent.FileOffered(new PeerId(offered.peerId()), offered.fileId(),
                description.fileName(), description.size())).whenComplete((done, failure) -> {
                    if (failure != null) {
                        unhandledOffers.add(offered.fileId());
                    }
                });
    }

    /** Refait les offres que l'orchestrateur n'a pas pu traiter, sauf celles de plus d'un jour. */
    void offerAgain() {
        Instant limit = clock.instant().minus(Inbox.REDELIVER_FOR);
        for (Long fileId : List.copyOf(unhandledOffers)) {
            unhandledOffers.remove(fileId);
            store.incoming(fileId).filter(i -> i.status() == IuStore.Status.OFFERED && !i.createdAt().isBefore(limit))
                    .ifPresent(this::offer);
        }
    }

    /** Oublie les réceptions commencées avant {@code limit}, sauf celles en cours. */
    void forgetBefore(Instant limit) {
        for (IuStore.Incoming incoming : store.incoming()) {
            if (incoming.createdAt().isBefore(limit) && incoming.status() != IuStore.Status.DOWNLOADING
                    && !transfers.running(incoming.fileId())) {
                store.deleteIncoming(incoming.fileId());
            }
        }
    }

    /**
     * Fragment de la description d'un fichier : une fois la description complète et vérifiée, le fichier est proposé à
     * l'orchestrateur.
     */
    void onFragment(IuStore.Contact contact, String body) {
        DescriptionFragment fragment;
        try {
            fragment = Codec.json().readValue(body, DescriptionFragment.class);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Fragment de description mal formé de la box {0} : écarté", contact.boxId());
            return;
        }
        if (!fragment.valid()) {
            LOG.log(Level.WARNING, "Fragment de description invalide de la box {0} : écarté", contact.boxId());
            return;
        }
        Optional<IuStore.Incoming> known = store.incoming(contact.boxId(), fragment.transferId());
        if (known.isEmpty()) {
            // Descriptions incomplètes d'un même pair : oubliées après un délai, et en nombre limité.
            List<IuStore.Incoming> collecting = store.incoming().stream()
                    .filter(i -> i.boxId().equals(contact.boxId()) && i.status() == IuStore.Status.COLLECTING)
                    .toList();
            Instant stale = clock.instant().minus(COLLECTING_FOR);
            collecting.stream().filter(i -> i.createdAt().isBefore(stale))
                    .forEach(i -> store.deleteIncoming(i.fileId()));
            if (collecting.stream().filter(i -> !i.createdAt().isBefore(stale)).count() >= MAX_COLLECTING) {
                LOG.log(Level.WARNING, "Box {0} : trop de descriptions de fichier incomplètes, fragment écarté",
                        contact.boxId());
                return;
            }
        }
        IuStore.Incoming incoming = known.orElseGet(() ->
                new IuStore.Incoming(store.nextId(), contact.peerId(), contact.boxId(), fragment.transferId(),
                        Collections.nCopies(fragment.parts(), null), null, null, List.of(),
                        IuStore.Status.COLLECTING, clock.instant()));
        if (incoming.status() != IuStore.Status.COLLECTING) {
            return; // description déjà complète : message rejoué
        }
        if (incoming.fragments().size() != fragment.parts()) {
            LOG.log(Level.WARNING, "Fragments incohérents pour le transfert {0} : écarté", fragment.transferId());
            return;
        }
        List<String> fragments = new ArrayList<>(incoming.fragments());
        fragments.set(fragment.part(), fragment.data());
        if (fragments.contains(null)) {
            store.save(new IuStore.Incoming(incoming.fileId(), incoming.peerId(), incoming.boxId(),
                    incoming.transferId(), fragments, null, null, List.of(), IuStore.Status.COLLECTING,
                    incoming.createdAt()));
            return;
        }
        String json = String.join("", fragments);
        FileDescription description;
        try {
            description = knownReplicas(FileDescription.fromJson(json), incoming.boxId());
            if (!description.transferId().equals(incoming.transferId())) {
                throw new ProtocolException("identifiant de transfert différent de celui des fragments");
            }
        } catch (ProtocolException | TransportException e) {
            LOG.log(Level.WARNING, "Description de fichier de la box {0} écartée : {1}", contact.boxId(),
                    e.getMessage());
            store.deleteIncoming(incoming.fileId());
            return;
        }
        IuStore.Incoming offered = new IuStore.Incoming(incoming.fileId(), incoming.peerId(), incoming.boxId(),
                incoming.transferId(), null, description.toJson(), null, List.of(), IuStore.Status.OFFERED,
                incoming.createdAt());
        store.save(offered);
        offer(offered);
    }

    /**
     * Les morceaux ne sont téléchargés que depuis les relais de l'organisation, configurés dans cette box, ou, pour une
     * box d'une organisation partenaire, depuis les relais que fixe sa reconnaissance : les répliques sur un autre
     * relais sont écartées (l'émetteur peut en utiliser que cette box ne connaît pas) ; un morceau sans réplique sur un
     * relais admis rend la description inutilisable.
     */
    private FileDescription knownReplicas(FileDescription description, UUID sender) {
        Set<String> allowed = new HashSet<>();
        settings.relays().forEach(r -> allowed.add(r.toString()));
        directory.partnerRelays(sender).forEach(r -> allowed.add(RelayUrl.normalize(r)));
        List<FileDescription.Chunk> chunks = new ArrayList<>();
        boolean filtered = false;
        for (FileDescription.Chunk chunk : description.chunks()) {
            List<FileDescription.Replica> replicas = chunk.replicas().stream()
                    .filter(r -> allowed.contains(RelayUrl.normalize(r.relay()))).toList();
            if (replicas.isEmpty()) {
                throw new TransportException("morceau sur un relais non admis (ni de l'organisation, ni autorisé pour "
                        + "l'organisation de l'émetteur) : "
                        + chunk.replicas().getFirst().relay());
            }
            filtered |= replicas.size() != chunk.replicas().size();
            chunks.add(new FileDescription.Chunk(chunk.index(), chunk.digest(), replicas));
        }
        if (!filtered) {
            return description;
        }
        LOG.log(Level.INFO, "Transfert {0} : répliques sur des relais inconnus de cette box écartées",
                description.transferId());
        return new FileDescription(description.suite(), description.transferId(), description.mode(),
                description.fileName(), description.chunkSize(), description.chunkCount(), description.size(),
                description.digest(), chunks, description.expiresAt());
    }

    /**
     * Accepte un fichier proposé et le télécharge dans {@code target}. Un fichier déjà reçu est de nouveau signalé ; un
     * téléchargement interrompu vers le même emplacement reprend où il en était.
     */
    void receive(long fileId, Path target) {
        IuStore.Incoming incoming = store.incoming(fileId)
                .filter(i -> i.status() != IuStore.Status.COLLECTING)
                .orElseThrow(() -> new TransportException("Fichier IU-T inconnu : " + fileId));
        if (incoming.status() == IuStore.Status.RECEIVED) {
            events.emit(fileId, new TransportEvent.FileReceived(new PeerId(incoming.peerId()), fileId,
                    Path.of(incoming.target())));
            return;
        }
        boolean sameTarget = target.toAbsolutePath().toString().equals(incoming.target());
        if (sameTarget && incoming.status() == IuStore.Status.DOWNLOADING && transfers.running(fileId)) {
            return; // déjà en cours : son état, qui avance, n'est pas réécrit
        }
        IuStore.Incoming downloading = new IuStore.Incoming(fileId, incoming.peerId(), incoming.boxId(),
                incoming.transferId(), null, incoming.description(), target.toAbsolutePath().toString(),
                sameTarget ? incoming.done() : List.of(), IuStore.Status.DOWNLOADING, incoming.createdAt());
        store.save(downloading);
        transfers.launch(fileId, () -> download(downloading));
    }

    private void download(IuStore.Incoming start) {
        FileDescription description = FileDescription.fromJson(start.description());
        Path target = Path.of(start.target());
        Set<Integer> done = ConcurrentHashMap.newKeySet();
        done.addAll(start.done());
        Places.Place place = receptions.new Place();
        try {
            place.acquire();
            try {
                Files.createDirectories(target.toAbsolutePath().getParent());
                (description.early() ? patientDownloader : downloader).download(description, target,
                        Set.copyOf(done), index -> {
                    done.add(index);
                    store.markReceived(start.fileId(), index);
                }, bytes -> listeners.emit(new TransportEvent.FileProgress(start.fileId(),
                        TransportEvent.Direction.RECEIVING, bytes, description.size())), place);
            } finally {
                place.release();
            }
            store.save(start.received());
            events.emit(start.fileId(),
                    new TransportEvent.FileReceived(new PeerId(start.peerId()), start.fileId(), target));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) { // quelle que soit la panne, l'orchestrateur doit la connaître
            if (transfers.closed()) {
                return; // arrêt de la box : la réception reprendra au démarrage
            }
            LOG.log(Level.WARNING, "Réception IU-T {0} en échec : {1}", start.fileId(), e.getMessage());
            try {
                store.save(start.withDone(done).with(IuStore.Status.FAILED));
            } catch (RuntimeException disk) { // disque plein : l'échec est signalé quand même
                LOG.log(Level.WARNING, "Échec de la réception IU-T {0} non enregistré : {1}", start.fileId(),
                        disk.getMessage());
            }
            events.emit(start.fileId(), new TransportEvent.FileFailed(start.fileId(), Retry.reason(e)));
        }
    }
}
