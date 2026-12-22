package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.protocol.Codec;
import com.imagunity.protocol.FileDescription;
import com.imagunity.protocol.SignedMessage;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.iu.file.IuFileClient;
import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.message.QueueAddress;
import com.imagunity.transport.iu.relay.RelayHarness;
import com.imagunity.transport.iu.relay.Retry;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Annonce anticipée (spécification § 6.6) : le destinataire télécharge au fil du téléversement. */
class IuTransportEarlyTest {

    @TempDir
    Path dir;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Retry quick = new Retry(Duration.ofSeconds(2), Duration.ofMillis(200), d -> Thread.sleep(20));
    private final Map<UUID, IuDirectory.Partner> entries = new ConcurrentHashMap<>();
    private final IuDirectory directory = new IuDirectory() {
        @Override
        public Optional<IuDirectory.Partner> partner(UUID boxId) {
            return Optional.ofNullable(entries.get(boxId));
        }

        @Override
        public Optional<IuDirectory.Partner> byAddress(String address) {
            return entries.values().stream().filter(p -> address.equals(p.address())).findFirst();
        }
    };
    private final List<IuTransport> opened = new ArrayList<>();

    @BeforeAll
    static void startRelay() throws Exception {
        RelayHarness.start();
    }

    @AfterEach
    void closeAll() {
        opened.forEach(IuTransport::close);
    }

    private IuTransport box(String name, UUID id, HybridKeyPair keys, HybridKemKeyPair kem, boolean early,
                            List<TransportEvent> events) {
        IuTransport transport = new IuTransport(new IuTransport.Settings(RelayHarness.relayUrl, dir.resolve(name),
                Duration.ofMinutes(10), 2, Duration.ofDays(8), early, 0), id, keys, kem, directory, http,
                Clock.systemUTC(), quick);
        opened.add(transport);
        transport.addListener(events::add);
        entries.put(id, new IuDirectory.Partner(id, "Site " + name, true, keys.publicKey(), kem.publicKey(),
                transport.contactAddress()));
        transport.start();
        return transport;
    }

    private static <T extends TransportEvent> T await(List<TransportEvent> events, Class<T> type)
            throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            for (TransportEvent event : events) {
                if (type.isInstance(event)) {
                    return type.cast(event);
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Pas d'événement " + type.getSimpleName() + " : " + events);
    }

    private Path packet(String name, int size) throws Exception {
        byte[] content = new byte[size];
        new Random(size).nextBytes(content);
        return Files.write(dir.resolve(name), content);
    }

    @Test
    void theReceiverStartsDownloadingBeforeTheChunksAreUploaded() throws Exception {
        List<TransportEvent> bEvents = new CopyOnWriteArrayList<>();
        IuTransport b = box("b", RelayHarness.B, RelayHarness.B_KEYS, RelayHarness.B_KEM, true, bEvents);

        // A crée les morceaux sans les téléverser, et annonce aussitôt le fichier (mode early).
        Path packet = packet("paquet-tot.tar.zst.iu1", 700_000);
        IuFileUploader uploader = new IuFileUploader(new IuFileClient(RelayHarness.relayUrl, http, Clock.systemUTC()),
                RelayHarness.A, RelayHarness.A_KEYS, Clock.systemUTC(), quick);
        IuFileUploader.UploadState state = uploader.prepare(packet, 256 * ChunkLayout.KIB, Duration.ofMinutes(10));
        FileDescription early = IuFileUploader.description(List.of(state), true);
        assertThat(early.early()).isTrue();
        entries.put(RelayHarness.A, new IuDirectory.Partner(RelayHarness.A, "Site a", true,
                RelayHarness.A_KEYS.publicKey(), RelayHarness.A_KEM.publicKey(), RelayHarness.relayUrl
                + "/iu/v1/queues/" + "a".repeat(43)));
        new IuMsgClient(http, Clock.systemUTC()).deposit(QueueAddress.parse(entries.get(RelayHarness.B).address()),
                RelayHarness.A, RelayHarness.A_KEYS, SignedMessage.of(IuTransport.FILE, RelayHarness.A, RelayHarness.B,
                        Codec.json().writeValueAsString(new DescriptionFragment(state.transferId(), 0, 1,
                                early.toJson())), Instant.now())
                        .seal(RelayHarness.A_KEYS, RelayHarness.B_KEM.publicKey()));

        TransportEvent.FileOffered offered = await(bEvents, TransportEvent.FileOffered.class);
        Path target = dir.resolve("recu/paquet-tot.tar.zst.iu1");
        b.receiveFile(offered.fileId(), target);
        Thread.sleep(300);
        assertThat(bEvents).as("rien à télécharger encore").noneMatch(TransportEvent.FileReceived.class::isInstance);
        assertThat(b.busy()).as("téléchargement en attente des morceaux").isTrue();

        // Le téléversement commence après : B reçoit les morceaux au fil de l'eau.
        uploader.upload(packet, state, s -> { }, n -> { });
        TransportEvent.FileReceived received = await(bEvents, TransportEvent.FileReceived.class);
        assertThat(Files.mismatch(packet, received.path())).isEqualTo(-1);
        byte[] last = Files.readAllBytes(received.path());
        assertThat(last).hasSize(700_000);
    }

    @Test
    void bothModesDeliverAndTheDescriptionSaysWhichOneWasUsed() throws Exception {
        for (boolean early : new boolean[] {true, false}) {
            List<TransportEvent> aEvents = new CopyOnWriteArrayList<>();
            List<TransportEvent> bEvents = new CopyOnWriteArrayList<>();
            String suffix = early ? "tot" : "complet";
            IuTransport a = box("a-" + suffix, RelayHarness.A, RelayHarness.A_KEYS, RelayHarness.A_KEM, early,
                    aEvents);
            IuTransport b = box("b-" + suffix, RelayHarness.B, RelayHarness.B_KEYS, RelayHarness.B_KEM, early,
                    bEvents);
            a.connect(entries.get(RelayHarness.B).address());
            PeerId toB = await(aEvents, TransportEvent.PeerConnected.class).peer();
            await(bEvents, TransportEvent.PeerConnected.class);

            Path packet = packet("paquet-" + suffix + ".tar.zst.iu1", 5_000_000);
            long fileId = a.sendFile(toB, packet);
            TransportEvent.FileOffered offered = await(bEvents, TransportEvent.FileOffered.class);
            assertThat(FileDescription.fromJson(b.store().incoming(offered.fileId()).orElseThrow().description())
                    .early()).isEqualTo(early);
            b.receiveFile(offered.fileId(), dir.resolve("recu-" + suffix + "/" + offered.fileName()));
            assertThat(Files.mismatch(packet, await(bEvents, TransportEvent.FileReceived.class).path())).isEqualTo(-1);
            assertThat(await(aEvents, TransportEvent.FileSent.class).fileId()).isEqualTo(fileId);
            assertThat(a.store().outgoing(fileId).orElseThrow().described()).isTrue();
            assertThat(a.store().outgoing(fileId).orElseThrow().state().paddingKey()).as("remplissage aléatoire")
                    .isNotNull();
            assertThat(a.outgoing().link().bytesPerSecond()).as("débit de la liaison mesuré").isPresent();
            a.close();
            b.close();
        }
    }

    /** Annonce à B un fichier de A, tel que décrit. */
    private void announce(IuFileUploader.UploadState state, boolean early) throws Exception {
        entries.put(RelayHarness.A, new IuDirectory.Partner(RelayHarness.A, "Site a", true,
                RelayHarness.A_KEYS.publicKey(), RelayHarness.A_KEM.publicKey(), RelayHarness.relayUrl
                + "/iu/v1/queues/" + "a".repeat(43)));
        new IuMsgClient(http, Clock.systemUTC()).deposit(QueueAddress.parse(entries.get(RelayHarness.B).address()),
                RelayHarness.A, RelayHarness.A_KEYS, SignedMessage.of(IuTransport.FILE, RelayHarness.A, RelayHarness.B,
                        Codec.json().writeValueAsString(new DescriptionFragment(state.transferId(), 0, 1,
                                IuFileUploader.description(List.of(state), early).toJson())), Instant.now())
                        .seal(RelayHarness.A_KEYS, RelayHarness.B_KEM.publicKey()));
    }

    private static TransportEvent.FileOffered offered(List<TransportEvent> events, String name) throws Exception {
        for (int i = 0; i < 500; i++) {
            for (TransportEvent event : events) {
                if (event instanceof TransportEvent.FileOffered o && o.fileName().equals(name)) {
                    return o;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Fichier non proposé : " + name);
    }

    @Test
    void sendersThatStoppedDoNotBlockTheOtherReceptions() throws Exception {
        List<TransportEvent> bEvents = new CopyOnWriteArrayList<>();
        IuTransport b = box("b-muets", RelayHarness.B, RelayHarness.B_KEYS, RelayHarness.B_KEM, true, bEvents);
        IuFileUploader uploader = new IuFileUploader(new IuFileClient(RelayHarness.relayUrl, http, Clock.systemUTC()),
                RelayHarness.A, RelayHarness.A_KEYS, Clock.systemUTC(), quick);
        // Autant de fichiers annoncés, mais jamais téléversés, que de réceptions simultanées (2).
        List<Path> packets = new java.util.ArrayList<>();
        List<IuFileUploader.UploadState> stalled = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Path packet = packet("muet-" + i + ".tar.zst.iu1", 600_000 + i);
            packets.add(packet);
            IuFileUploader.UploadState state = uploader.prepare(packet, 256 * ChunkLayout.KIB, Duration.ofMinutes(10));
            stalled.add(state);
            announce(state, true);
            b.receiveFile(offered(bEvents, "muet-" + i + ".tar.zst.iu1").fileId(), dir.resolve("recu/muet-" + i));
        }
        Path complete = packet("complet.tar.zst.iu1", 600_000);
        IuFileUploader.UploadState ready = uploader.prepare(complete, 256 * ChunkLayout.KIB, Duration.ofMinutes(10));
        announce(uploader.upload(complete, ready, s -> { }, n -> { }), false);
        long completeId = offered(bEvents, "complet.tar.zst.iu1").fileId();
        b.receiveFile(completeId, dir.resolve("recu/complet"));

        TransportEvent.FileReceived received = await(bEvents, TransportEvent.FileReceived.class);
        assertThat(received.fileId()).as("le fichier complet n'attend pas les émetteurs arrêtés").isEqualTo(completeId);
        assertThat(Files.mismatch(complete, received.path())).isEqualTo(-1);

        // Un émetteur redémarre : sa réception, restée en attente, se termine.
        uploader.upload(packets.getFirst(), stalled.getFirst(), s -> { }, n -> { });
        for (int i = 0; i < 500 && bEvents.stream().filter(TransportEvent.FileReceived.class::isInstance).count() < 2;
                i++) {
            Thread.sleep(20);
        }
        assertThat(Files.mismatch(packets.getFirst(), dir.resolve("recu/muet-0"))).isEqualTo(-1);
    }

    @Test
    void anAbandonedEarlySendStopsTheReceiver() throws Exception {
        List<TransportEvent> bEvents = new CopyOnWriteArrayList<>();
        IuTransport b = box("b-abandon", RelayHarness.B, RelayHarness.B_KEYS, RelayHarness.B_KEM, true, bEvents);
        Path packet = packet("paquet-abandon.tar.zst.iu1", 300_000);
        IuFileUploader uploader = new IuFileUploader(new IuFileClient(RelayHarness.relayUrl, http, Clock.systemUTC()),
                RelayHarness.A, RelayHarness.A_KEYS, Clock.systemUTC(), quick);
        IuFileUploader.UploadState state = uploader.prepare(packet, 256 * ChunkLayout.KIB, Duration.ofMinutes(10));
        entries.put(RelayHarness.A, new IuDirectory.Partner(RelayHarness.A, "Site a", true,
                RelayHarness.A_KEYS.publicKey(), RelayHarness.A_KEM.publicKey(), RelayHarness.relayUrl
                + "/iu/v1/queues/" + "a".repeat(43)));
        new IuMsgClient(http, Clock.systemUTC()).deposit(QueueAddress.parse(entries.get(RelayHarness.B).address()),
                RelayHarness.A, RelayHarness.A_KEYS, SignedMessage.of(IuTransport.FILE, RelayHarness.A, RelayHarness.B,
                        Codec.json().writeValueAsString(new DescriptionFragment(state.transferId(), 0, 1,
                                IuFileUploader.description(List.of(state), true).toJson())), Instant.now())
                        .seal(RelayHarness.A_KEYS, RelayHarness.B_KEM.publicKey()));
        TransportEvent.FileOffered offered = await(bEvents, TransportEvent.FileOffered.class);
        b.receiveFile(offered.fileId(), dir.resolve("recu-abandon/" + offered.fileName()));
        Thread.sleep(200);

        // L'émetteur abandonne : ses morceaux sont retirés du relais, le destinataire reçoit un refus définitif.
        uploader.delete(state);
        assertThat(await(bEvents, TransportEvent.FileFailed.class).fileId()).isEqualTo(offered.fileId());
    }
}
