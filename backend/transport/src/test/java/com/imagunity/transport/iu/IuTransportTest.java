package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.Codec;
import com.imagunity.protocol.FileDescription;
import com.imagunity.protocol.MessageEnvelope;
import com.imagunity.protocol.SignedMessage;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.message.QueueAddress;
import com.imagunity.transport.iu.relay.RelayHarness;
import com.imagunity.transport.iu.relay.Retry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Adaptateur IU-T du {@code TransportPort}, de bout en bout contre un vrai relais : deux box A et B. */
class IuTransportTest {

    @TempDir
    Path dir;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Retry quick = new Retry(Duration.ofSeconds(2), Duration.ofMillis(200), d -> Thread.sleep(20));
    /** Annuaire des essais : entrées modifiables (adresse, statut). */
    private final Map<UUID, IuDirectory.Partner> entries = new ConcurrentHashMap<>();
    /** Fédération : relais admis pour les box d'un partenaire, refus d'échange (« soi→autre »). */
    private final Map<UUID, List<String>> partnerRelays = new ConcurrentHashMap<>();
    private final Map<String, String> refusals = new ConcurrentHashMap<>();
    /** Les refus tiennent à un annuaire figé : ils peuvent se lever. */
    private volatile boolean directoryFrozen;
    private final IuDirectory directory = new IuDirectory() {
        @Override
        public List<String> partnerRelays(UUID boxId) {
            return partnerRelays.getOrDefault(boxId, List.of());
        }

        @Override
        public Optional<String> refusal(UUID self, UUID other) {
            return Optional.ofNullable(refusals.get(self + "→" + other));
        }

        @Override
        public boolean refusalMayLift(UUID self, UUID other) {
            return directoryFrozen && refusal(self, other).isPresent();
        }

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

    /** Box de l'essai : son transport et les événements reçus. */
    private record Box(IuTransport transport, List<TransportEvent> events) {

        <T extends TransportEvent> T await(Class<T> type, Predicate<T> condition) throws InterruptedException {
            for (int i = 0; i < 600; i++) {
                for (TransportEvent event : events) {
                    if (type.isInstance(event) && condition.test(type.cast(event))) {
                        return type.cast(event);
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("Pas d'événement " + type.getSimpleName() + " : " + events);
        }

        <T extends TransportEvent> T await(Class<T> type) throws InterruptedException {
            return await(type, e -> true);
        }

        <T extends TransportEvent> List<T> all(Class<T> type) {
            return events.stream().filter(type::isInstance).map(type::cast).toList();
        }
    }

    private Box box(String name, UUID id, HybridKeyPair keys, HybridKemKeyPair kem, boolean start) {
        IuTransport transport = new IuTransport(new IuTransport.Settings(URI.create(RelayHarness.relayUrl + "/"),
                dir.resolve(name), Duration.ofHours(1), 2, Duration.ofDays(8)), id, keys, kem, directory, http,
                Clock.systemUTC(), quick);
        opened.add(transport);
        List<TransportEvent> events = new CopyOnWriteArrayList<>();
        transport.addListener(events::add);
        String address = transport.contactAddress();
        entries.put(id, new IuDirectory.Partner(id, "Site " + name.toUpperCase(), true, keys.publicKey(),
                kem.publicKey(), address));
        if (start) {
            transport.start();
        }
        return new Box(transport, events);
    }

    private Box a(boolean start) {
        return box("a", RelayHarness.A, RelayHarness.A_KEYS, RelayHarness.A_KEM, start);
    }

    private Box b(boolean start) {
        return box("b", RelayHarness.B, RelayHarness.B_KEYS, RelayHarness.B_KEM, start);
    }

    /** A appaire B par son adresse d'annuaire ; B crée le contact à la réception. */
    private PeerId[] pair(Box a, Box b) throws InterruptedException {
        a.transport().connect(entries.get(RelayHarness.B).address());
        PeerId bAtA = a.await(TransportEvent.PeerConnected.class).peer();
        PeerId aAtB = b.await(TransportEvent.PeerConnected.class).peer();
        return new PeerId[] {bAtA, aAtB};
    }

    private static Path randomFile(Path file, int size) throws Exception {
        byte[] content = new byte[size];
        new Random(size).nextBytes(content);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
        return file;
    }

    @Test
    void pairsThroughTheDirectoryThenExchangesMessagesAndFiles() throws Exception {
        Box a = a(true);
        Box b = b(true);
        assertThat(a.transport().addressKind()).isEqualTo("iu");
        assertThat(a.transport().contactAddress()).as("file créée une fois").isEqualTo(entries.get(RelayHarness.A)
                .address());

        PeerId[] peers = pair(a, b);
        assertThat(b.await(TransportEvent.PeerConnected.class).displayName()).isEqualTo("Site A");
        assertThat(a.await(TransportEvent.PeerConnected.class).displayName()).isEqualTo("Site B");
        a.transport().connect(entries.get(RelayHarness.B).address());
        assertThat(a.all(TransportEvent.PeerConnected.class)).as("même contact").extracting(e -> e.peer())
                .containsOnly(peers[0]);

        a.transport().sendMessage(peers[0], "{\"type\":\"annonce\"}");
        b.transport().sendMessage(peers[1], "accusé");
        assertThat(b.await(TransportEvent.MessageReceived.class).text()).isEqualTo("{\"type\":\"annonce\"}");
        assertThat(a.await(TransportEvent.MessageReceived.class).text()).isEqualTo("accusé");
        assertThat(b.await(TransportEvent.MessageReceived.class).peer()).isEqualTo(peers[1]);

        // Fichier de 9 Mo : 3 morceaux, description en plusieurs fragments.
        a.transport().outgoing().fragmentSize(300);
        Path packet = randomFile(dir.resolve("envoi/paquet-1.tar.zst.iu1"), 9_000_000);
        long fileId = a.transport().sendFile(peers[0], packet);
        assertThat(a.await(TransportEvent.FileSent.class).fileId()).isEqualTo(fileId);
        assertThat(a.all(TransportEvent.FileProgress.class)).isNotEmpty()
                .allSatisfy(p -> assertThat(p.direction()).isEqualTo(TransportEvent.Direction.SENDING))
                .last().satisfies(p -> assertThat(p.ratio()).isEqualTo(1.0));
        TransportEvent.FileOffered offered = b.await(TransportEvent.FileOffered.class);
        assertThat(offered.fileName()).isEqualTo("paquet-1.tar.zst.iu1");
        assertThat(offered.size()).isEqualTo(9_000_000);
        assertThat(offered.peer()).isEqualTo(peers[1]);

        Path target = dir.resolve("recu/" + offered.fileId() + "-paquet-1.tar.zst.iu1");
        b.transport().receiveFile(offered.fileId(), target);
        TransportEvent.FileReceived received = b.await(TransportEvent.FileReceived.class);
        assertThat(received.fileId()).isEqualTo(offered.fileId());
        assertThat(Files.mismatch(packet, received.path())).isEqualTo(-1);
        assertThat(b.all(TransportEvent.FileProgress.class)).isNotEmpty()
                .allSatisfy(p -> assertThat(p.direction()).isEqualTo(TransportEvent.Direction.RECEIVING));
        assertThat(b.transport().store().incoming(offered.fileId())).hasValueSatisfying(i -> {
            assertThat(i.status()).isEqualTo(IuStore.Status.RECEIVED);
            assertThat(i.description()).as("clés de retrait oubliées une fois le fichier reçu").isNull();
        });
        b.transport().receiveFile(offered.fileId(), target);
        assertThat(b.all(TransportEvent.FileReceived.class)).as("déjà reçu : redit").hasSize(2);

        // Rattrapage : ce qui est reçu ou envoyé est rejoué.
        b.transport().catchUp();
        a.transport().catchUp();
        assertThat(b.all(TransportEvent.FileReceived.class)).hasSize(3);
        assertThat(a.all(TransportEvent.FileSent.class)).hasSize(2);

        a.transport().discardSentFile(fileId);
        a.transport().discardSentFile(424242);
        for (int i = 0; i < 200 && a.transport().store().outgoing(fileId).isPresent(); i++) {
            Thread.sleep(20);
        }
        assertThat(a.transport().store().outgoing(fileId)).isEmpty();
    }

    @Test
    void aMessageAlreadyHandledIsIgnoredAfterARestart() throws Exception {
        Box a = a(true);
        Box b = b(true);
        PeerId[] peers = pair(a, b);
        SignedMessage text = SignedMessage.of(IuTransport.TEXT, RelayHarness.A, RelayHarness.B, "une seule fois",
                Instant.now());
        b.transport().inbox().onMessage(text);
        assertThat(b.await(TransportEvent.MessageReceived.class, m -> m.text().equals("une seule fois")).peer())
                .isEqualTo(peers[1]);
        b.transport().close();
        Box restarted = b(false);
        restarted.transport().inbox().onMessage(text); // redéposé par un relais après le redémarrage
        Thread.sleep(200);
        assertThat(restarted.all(TransportEvent.MessageReceived.class)).as("anti-rejeu gardé sur disque").isEmpty();
    }

    @Test
    void aMessageThatCouldNotBeHandledIsDeliveredAgainEvenAfterARestart() throws Exception {
        Box a = a(true);
        Box b = b(false);
        b.transport().redeliverEvery(Duration.ofMillis(50));
        java.util.concurrent.atomic.AtomicBoolean databaseDown = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.function.Function<TransportEvent, java.util.concurrent.CompletableFuture<Void>> handler = event ->
                java.util.concurrent.CompletableFuture.runAsync(() -> {
                    if (event instanceof TransportEvent.MessageReceived && databaseDown.get()) {
                        throw new IllegalStateException("base indisponible");
                    }
                });
        b.transport().subscribe(handler);
        b.transport().start();
        PeerId[] peers = pair(a, b);
        a.transport().sendMessage(peers[0], "accusé");
        for (int i = 0; i < 600 && b.all(TransportEvent.MessageReceived.class).size() < 3; i++) {
            Thread.sleep(20);
        }
        assertThat(b.all(TransportEvent.MessageReceived.class)).as("remis tant qu'il n'est pas traité")
                .hasSizeGreaterThanOrEqualTo(3).extracting(TransportEvent.MessageReceived::text).containsOnly("accusé");
        b.transport().close();
        assertThat(b.transport().store().received()).as("gardé sur disque").hasSize(1);

        // Un message trop ancien a encore droit à un essai au démarrage (box longtemps arrêtée).
        IuStore.Received old = b.transport().store().addReceived(peers[1].value(), "ancien",
                Instant.now().minus(Duration.ofDays(3)));
        databaseDown.set(false);
        Box restarted = b(false);
        restarted.transport().subscribe(handler);
        restarted.transport().start();
        assertThat(restarted.await(TransportEvent.MessageReceived.class, m -> m.text().equals("accusé")).peer())
                .isEqualTo(peers[1]);
        restarted.await(TransportEvent.MessageReceived.class, m -> m.text().equals("ancien"));
        for (int i = 0; i < 250 && !restarted.transport().store().received().isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(restarted.transport().store().received()).as("traités : oubliés, dont " + old.seq()).isEmpty();
    }

    @Test
    void aMessageNeverHandledIsGivenUpAfterADay() throws Exception {
        Box b = b(false);
        b.transport().redeliverEvery(Duration.ofMillis(50));
        b.transport().addListener(event -> {
            throw new IllegalStateException("écouteur en panne");
        });
        b.transport().store().addReceived(1, "impossible", Instant.now().minus(Duration.ofDays(3)));
        b.transport().start();
        for (int i = 0; i < 250 && !b.transport().store().received().isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(b.transport().store().received()).isEmpty();
        assertThat(b.all(TransportEvent.MessageReceived.class)).as("un essai avant l'abandon").isNotEmpty();
    }

    @Test
    void transfersResumeAfterARestartOfEitherBox() throws Exception {
        Box a = a(true);
        Box b = b(true);
        PeerId[] peers = pair(a, b);

        // A s'arrête juste après avoir confié le fichier : l'envoi reprend à son redémarrage.
        Path packet = randomFile(dir.resolve("envoi/paquet-2.tar.zst.iu1"), 6_000_000);
        long fileId = a.transport().sendFile(peers[0], packet);
        a.transport().close();
        Box a2 = a(true);
        assertThat(a2.await(TransportEvent.FileSent.class).fileId()).isEqualTo(fileId);

        TransportEvent.FileOffered offered = b.await(TransportEvent.FileOffered.class);
        // B s'arrête avant d'accepter : le fichier est proposé de nouveau au rattrapage.
        b.transport().close();
        Box b2 = b(false);
        b2.transport().catchUp();
        assertThat(b2.await(TransportEvent.FileOffered.class).fileId()).isEqualTo(offered.fileId());
        b2.transport().start();
        Path target = dir.resolve("recu/paquet-2.tar.zst.iu1");
        b2.transport().receiveFile(offered.fileId(), target);
        // Arrêt en cours de téléchargement : la réception reprend au démarrage suivant.
        b2.transport().close();
        Box b3 = b(true);
        TransportEvent.FileReceived received = b3.await(TransportEvent.FileReceived.class);
        assertThat(Files.mismatch(packet, received.path())).isEqualTo(-1);
        assertThat(b3.transport().busy()).isFalse();
    }

    @Test
    void messagesWaitInTheOutboxWhileTheRelayRefusesThem() throws Exception {
        Box a = a(true);
        Box b = b(true);
        PeerId[] peers = pair(a, b);
        IuDirectory.Partner real = entries.get(RelayHarness.B);
        // Adresse de B inconnue du relais (file renouvelée, annuaire pas encore à jour) : le message attend.
        entries.put(RelayHarness.B, new IuDirectory.Partner(real.boxId(), real.displayName(), true,
                real.signingKey(), real.encryptionKey(), RelayHarness.relayUrl + "/iu/v1/queues/" + "x".repeat(43)));
        a.transport().sendMessage(peers[0], "patience");
        assertThat(a.transport().outbox().flush()).isFalse();
        assertThat(a.transport().store().pending()).hasSize(1);
        entries.put(RelayHarness.B, real);
        assertThat(b.await(TransportEvent.MessageReceived.class, m -> m.text().equals("patience"))).isNotNull();
        assertThat(a.transport().store().pending()).isEmpty();

        // Box sans adresse, puis relais injoignable : gardé ; trop vieux : abandonné.
        entries.put(RelayHarness.B, new IuDirectory.Partner(real.boxId(), real.displayName(), false,
                real.signingKey(), real.encryptionKey(), real.address()));
        IuStore store = new IuStore(dir.resolve("boite"));
        Instant now = Instant.parse("2026-11-12T10:00:00Z");
        IuOutbox outbox = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), RelayHarness.A,
                RelayHarness.A_KEYS, id -> List.of(), Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(1));
        store.addPending(RelayHarness.B, new byte[] {1}, now);
        assertThat(outbox.flush()).isFalse();
        IuOutbox down = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), RelayHarness.A,
                RelayHarness.A_KEYS, id -> List.of(QueueAddress.parse("http://127.0.0.1:1/iu/v1/queues/"
                + "y".repeat(43))), Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(1));
        assertThat(down.flush()).isFalse();
        IuOutbox later = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), RelayHarness.A,
                RelayHarness.A_KEYS, id -> List.of(), Clock.fixed(now.plus(Duration.ofDays(2)),
                ZoneOffset.UTC), Duration.ofDays(1));
        assertThat(later.flush()).isTrue();
        assertThat(store.pending()).isEmpty();
        // Refus définitif (message vide) : abandonné.
        store.addPending(RelayHarness.B, new byte[0], now);
        IuOutbox refused = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), RelayHarness.A,
                RelayHarness.A_KEYS, id -> List.of(QueueAddress.parse(real.address())),
                Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(1));
        assertThat(refused.flush()).isTrue();
        assertThat(store.pending()).isEmpty();
        refused.close();

        // Box inconnue du relais du destinataire (organisation partenaire qui ne l'a pas reconnue) : gardé, signalé.
        store.addPending(RelayHarness.B, new byte[] {1}, now);
        UUID stranger = UUID.randomUUID();
        IuOutbox oneWay = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), stranger,
                HybridKeyPair.generate(), id -> List.of(QueueAddress.parse(real.address())),
                Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(1), id -> true);
        assertThat(oneWay.flush()).isFalse();
        assertThat(oneWay.flush()).as("signalé une fois par heure").isFalse();
        IuOutbox local = new IuOutbox(store, new IuMsgClient(http, Clock.systemUTC()), stranger,
                HybridKeyPair.generate(), id -> List.of(QueueAddress.parse(real.address())),
                Clock.fixed(now, ZoneOffset.UTC), Duration.ofDays(1), id -> false);
        assertThat(local.flush()).isFalse();
        assertThat(store.pending()).hasSize(1);
        store.removePending(store.pending().getFirst().seq());
    }

    @Test
    void refusesWhatTheDirectoryDoesNotAllow() throws Exception {
        Box a = a(true);
        Box b = b(true);
        assertThatThrownBy(() -> a.transport().connect("simplex:/contact#x"))
                .hasMessageContaining("invalide");
        assertThatThrownBy(() -> a.transport().connect(RelayHarness.relayUrl + "/iu/v1/queues/"
                + "z".repeat(43))).hasMessageContaining("Aucune box");
        assertThatThrownBy(() -> a.transport().connect(entries.get(RelayHarness.A).address()))
                .hasMessageContaining("cette box");
        assertThatThrownBy(() -> a.transport().sendMessage(new PeerId(999), "x")).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> a.transport().receiveFile(999, dir.resolve("x"))).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> a.transport().sendFile(new PeerId(1), dir.resolve("absent")))
                .hasMessageContaining("introuvable");

        PeerId[] peers = pair(a, b);
        IuDirectory.Partner real = entries.get(RelayHarness.B);
        entries.put(RelayHarness.B, new IuDirectory.Partner(real.boxId(), real.displayName(), false,
                real.signingKey(), real.encryptionKey(), real.address()));
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x")).hasMessageContaining("non active");
        entries.put(RelayHarness.B, new IuDirectory.Partner(real.boxId(), real.displayName(), true,
                real.signingKey(), null, real.address()));
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x")).hasMessageContaining("sans clés");
        entries.remove(RelayHarness.B);
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x")).hasMessageContaining("absente");
        entries.put(RelayHarness.B, real);
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x".repeat(70_000)))
                .hasMessageContaining("trop long");

        // Messages reçus que B écarte : émetteur inactif, type inconnu, fragments invalides, autre relais.
        IuMsgClient client = new IuMsgClient(http, Clock.systemUTC());
        QueueAddress toB = QueueAddress.parse(real.address());
        IuDirectory.Partner aEntry = entries.get(RelayHarness.A);
        entries.put(RelayHarness.A, new IuDirectory.Partner(aEntry.boxId(), aEntry.displayName(), false,
                aEntry.signingKey(), aEntry.encryptionKey(), aEntry.address()));
        b.transport().inbox().onMessage(SignedMessage.of(IuTransport.TEXT, RelayHarness.A, RelayHarness.B, "d'une box révoquée",
                Instant.now()));
        entries.remove(RelayHarness.A);
        b.transport().inbox().onMessage(SignedMessage.of(IuTransport.TEXT, RelayHarness.A, RelayHarness.B, "d'une box inconnue",
                Instant.now()));
        entries.put(RelayHarness.A, aEntry);
        deposit(client, toB, "inconnu", "x");
        deposit(client, toB, IuTransport.FILE, "pas du JSON");
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("TTTTTTTTTTTTTTTTTTTTt1", 3, 2, "x")));
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("TTTTTTTTTTTTTTTTTTTTt2", 0, 1, "{\"pas\":\"une description\"}")));
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("TTTTTTTTTTTTTTTTTTTTt3", 0, 2, "{")));
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("TTTTTTTTTTTTTTTTTTTTt3", 1, 3, "}")));
        FileDescription elsewhere = new FileDescription("IU1", "AAAAAAAAAAAAAAAAAAAAAA", FileDescription.COMPLETE,
                "paquet.tar.zst.iu1", 256 * 1024, 1, 10, "0".repeat(64), List.of(new FileDescription.Chunk(0,
                "0".repeat(64), List.of(new FileDescription.Replica("https://ailleurs.example", "r".repeat(43),
                Codec.base64Url(java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
                        .getPrivate().getEncoded()))))), Instant.now().plus(Duration.ofHours(1)));
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("TTTTTTTTTTTTTTTTTTTTt4", 0, 1, elsewhere.toJson())));
        deposit(client, toB, IuTransport.TEXT, "fin");
        assertThat(b.await(TransportEvent.MessageReceived.class, m -> m.text().equals("fin"))).isNotNull();
        assertThat(b.all(TransportEvent.MessageReceived.class)).extracting(TransportEvent.MessageReceived::text)
                .doesNotContain("d'une box révoquée", "d'une box inconnue");
        assertThat(b.all(TransportEvent.FileOffered.class)).isEmpty();
        assertThat(b.transport().store().incoming()).as("seule t3 attend sa suite")
                .extracting(IuStore.Incoming::transferId).containsExactly("TTTTTTTTTTTTTTTTTTTTt3");
    }

    @Test
    void partnerOrganizationsFollowTheFederationRules() throws Exception {
        Box a = a(true);
        Box b = b(true);
        PeerId[] peers = pair(a, b);
        IuMsgClient client = new IuMsgClient(http, Clock.systemUTC());
        QueueAddress toB = QueueAddress.parse(entries.get(RelayHarness.B).address());

        // Hors du périmètre de l'accord : rien ne part, et ce qui arrive est écarté.
        refusals.put(RelayHarness.A + "→" + RelayHarness.B, "Accord avec « bourgogne-fc » révoqué");
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x")).hasMessageContaining("révoqué");
        IuDirectory.Partner bEntry = entries.remove(RelayHarness.B);
        assertThatThrownBy(() -> a.transport().sendMessage(peers[0], "x")).as("hors périmètre : motif de l'accord")
                .hasMessageContaining("révoqué");
        entries.put(RelayHarness.B, bEntry);
        refusals.clear();
        refusals.put(RelayHarness.B + "→" + RelayHarness.A, "hors du périmètre");
        b.transport().inbox().onMessage(SignedMessage.of(IuTransport.TEXT, RelayHarness.A, RelayHarness.B, "hors périmètre",
                Instant.now()));
        refusals.clear();

        // Morceaux sur le relais d'une organisation partenaire : admis seulement s'il figure dans l'accord.
        String partnerRelay = "https://relais.partenaire.example";
        FileDescription onPartnerRelay = new FileDescription("IU1", "PPPPPPPPPPPPPPPPPPPPPP", FileDescription.COMPLETE,
                "paquet.tar.zst.iu1", 256 * 1024, 1, 10, "0".repeat(64), List.of(new FileDescription.Chunk(0,
                "0".repeat(64), List.of(new FileDescription.Replica(partnerRelay + "/", "r".repeat(43),
                Codec.base64Url(java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
                        .getPrivate().getEncoded()))))), Instant.now().plus(Duration.ofHours(1)));
        partnerRelays.put(RelayHarness.A, List.of(partnerRelay));
        deposit(client, toB, IuTransport.FILE, Codec.json().writeValueAsString(
                new DescriptionFragment("PPPPPPPPPPPPPPPPPPPPPP", 0, 1, onPartnerRelay.toJson())));
        deposit(client, toB, IuTransport.TEXT, "fin");
        assertThat(b.await(TransportEvent.MessageReceived.class, m -> m.text().equals("fin"))).isNotNull();
        assertThat(b.all(TransportEvent.MessageReceived.class)).extracting(TransportEvent.MessageReceived::text)
                .doesNotContain("hors périmètre");
        assertThat(b.await(TransportEvent.FileOffered.class)).isNotNull();
    }

    private static void deposit(IuMsgClient client, QueueAddress to, String type, String body) throws Exception {
        client.deposit(to, RelayHarness.A, RelayHarness.A_KEYS, SignedMessage.of(type, RelayHarness.A, RelayHarness.B, body,
                Instant.now()).seal(RelayHarness.A_KEYS, RelayHarness.B_KEM.publicKey()));
    }

    @Test
    void aFullSizeFragmentStillFitsInOneMessage() throws Exception {
        // Description réelle d'un gros paquet : morceaux aux clés aléatoires (le pire cas pour la taille).
        List<IuFileUploader.ChunkState> chunks = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            String key = Codec.base64Url(java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
                    .getPrivate().getEncoded());
            chunks.add(new IuFileUploader.ChunkState(i, "%064x".formatted(i), "s".repeat(43), key,
                    "r".repeat(43), key, true));
        }
        String json = IuFileUploader.description(List.of(new IuFileUploader.UploadState("AAAAAAAAAAAAAAAAAAAAAA",
                "paquet.tar.zst.iu1", RelayHarness.relayUrl.toString(), 4 * 1024 * 1024, 300L * 4 * 1024 * 1024,
                "0".repeat(64), Instant.now(), chunks)), false).toJson();
        assertThat(json.length()).isGreaterThan(2 * DescriptionFragment.SIZE);
        String body = Codec.json().writeValueAsString(new DescriptionFragment("AAAAAAAAAAAAAAAAAAAAAA", 0, 9,
                json.substring(0, DescriptionFragment.SIZE)));
        byte[] sealed = SignedMessage.of(IuTransport.FILE, RelayHarness.A, RelayHarness.B, body, Instant.now())
                .seal(RelayHarness.A_KEYS, RelayHarness.B_KEM.publicKey());
        assertThat(MessageEnvelope.open(sealed, RelayHarness.B_KEM).length).isLessThan(MessageEnvelope.MAX_CONTENT);
    }

    @Test
    void forgetsFinishedTransfersAfterAWhileAndRejectsBadSettings() throws Exception {
        IuStore store = new IuStore(dir.resolve("vieux"));
        Instant old = Instant.now().minus(Duration.ofDays(30));
        store.save(new IuStore.Incoming(1, 1, RelayHarness.A, "t", null, null, null, List.of(),
                IuStore.Status.RECEIVED, old));
        store.save(new IuStore.Incoming(2, 1, RelayHarness.A, "u", null, null, null, List.of(),
                IuStore.Status.COLLECTING, Instant.now()));
        store.save(new IuStore.Outgoing(3, 1, RelayHarness.A, "x", null, true, old));
        IuTransport transport = new IuTransport(new IuTransport.Settings(RelayHarness.relayUrl, dir.resolve("vieux"),
                Duration.ofHours(1), 1, Duration.ofDays(8)), RelayHarness.A, RelayHarness.A_KEYS, RelayHarness.A_KEM,
                directory, http, Clock.systemUTC(), quick);
        opened.add(transport);
        transport.start();
        transport.start();
        assertThat(store.incoming()).extracting(IuStore.Incoming::fileId).containsExactly(2L);
        assertThat(store.outgoing()).isEmpty();
        assertThatThrownBy(() -> new IuTransport.Settings(RelayHarness.relayUrl, dir, Duration.ofHours(1), 0,
                Duration.ofDays(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IuStore(Files.writeString(dir.resolve("fichier"), "x")))
                .isInstanceOf(TransportException.class);
    }

    @Test
    void finishedTransfersAreAlsoForgottenWhileTheBoxKeepsRunning() throws Exception {
        IuTransport transport = new IuTransport(new IuTransport.Settings(RelayHarness.relayUrl, dir.resolve("longtemps"),
                Duration.ofHours(1), 1, Duration.ofDays(8)), RelayHarness.A, RelayHarness.A_KEYS, RelayHarness.A_KEM,
                directory, http, Clock.systemUTC(), quick);
        opened.add(transport);
        transport.cleanupEvery(Duration.ofMillis(50));
        transport.start();
        // Terminés après le démarrage : ils n'attendent pas le redémarrage suivant.
        Instant old = Instant.now().minus(Duration.ofDays(30));
        IuStore store = transport.store();
        store.save(new IuStore.Incoming(1, 1, RelayHarness.A, "t", null, null, null, List.of(),
                IuStore.Status.RECEIVED, old));
        store.save(new IuStore.Incoming(2, 1, RelayHarness.A, "u", null, null, null, List.of(),
                IuStore.Status.DOWNLOADING, old));
        store.save(new IuStore.Outgoing(3, 1, RelayHarness.A, "x", null, true, old));
        for (int i = 0; i < 250 && store.incoming().size() + store.outgoing().size() > 1; i++) {
            Thread.sleep(20);
        }
        assertThat(store.incoming()).as("réception en cours gardée").extracting(IuStore.Incoming::fileId)
                .containsExactly(2L);
        assertThat(store.outgoing()).isEmpty();
    }

    @Test
    void anUnreachableRelayIsRetriedAndAFailedSendIsReported() throws Exception {
        Box b = b(true);
        // Relais injoignable : la file n'est pas créée, la relève est réessayée en arrière-plan sans bloquer.
        IuTransport offline = offline();
        List<TransportEvent> events = new CopyOnWriteArrayList<>();
        offline.addListener(events::add);
        String reserved = offline.contactAddress();
        assertThat(reserved).as("adresse réservée, stable").startsWith("http://127.0.0.1:1/iu/v1/queues/")
                .isEqualTo(offline.contactAddress());
        offline.start();
        Thread.sleep(100);

        // L'envoi d'un fichier échoue (relais injoignable) : FileFailed, état oublié.
        long fileId = sendWhileOffline(offline);
        Box failed = new Box(offline, events);
        assertThat(failed.await(TransportEvent.FileFailed.class).fileId()).isEqualTo(fileId);
        awaitForgotten(offline.store(), fileId);
        offline.close();
        b.transport().close();
    }

    @Test
    void aFailedSendIsSignalledAgainAfterARestartUntilItIsHandled() throws Exception {
        b(true);
        IuTransport stopped = offline();
        List<TransportEvent> events = new CopyOnWriteArrayList<>();
        stopped.addListener(events::add);
        stopped.addListener(event -> { // la box s'arrête avant que l'orchestrateur ait traité l'échec
            throw new IllegalStateException("base fermée");
        });
        long fileId = sendWhileOffline(stopped);
        TransportEvent.FileFailed failure = new Box(stopped, events).await(TransportEvent.FileFailed.class);
        stopped.close();

        IuTransport restarted = offline();
        List<TransportEvent> replayed = new CopyOnWriteArrayList<>();
        restarted.addListener(replayed::add);
        restarted.start();
        restarted.catchUp();
        restarted.catchUp();
        Thread.sleep(200);

        assertThat(replayed).as("une fois, sans nouvel envoi")
                .containsExactly(new TransportEvent.FileFailed(fileId, failure.reason()));
        assertThat(restarted.store().outgoing(fileId)).as("oublié une fois traité").isEmpty();
    }

    /** Box A dont le relais est injoignable ; un deuxième appel la redémarre sur le même état. */
    private IuTransport offline() {
        IuTransport offline = new IuTransport(new IuTransport.Settings(URI.create("http://127.0.0.1:1"),
                dir.resolve("hors-ligne"), Duration.ofHours(1), 1, Duration.ofDays(8)), RelayHarness.A,
                RelayHarness.A_KEYS, RelayHarness.A_KEM, directory, http, Clock.systemUTC(),
                new Retry(Duration.ZERO, Duration.ofMillis(10), d -> Thread.sleep(5)));
        opened.add(offline);
        return offline;
    }

    /** L'état d'un envoi en échec est oublié juste après le traitement de l'événement. */
    static void awaitForgotten(IuStore store, long fileId) throws InterruptedException {
        for (int i = 0; i < 250 && store.outgoing(fileId).isPresent(); i++) {
            Thread.sleep(20);
        }
        assertThat(store.outgoing(fileId)).isEmpty();
    }

    private long sendWhileOffline(IuTransport offline) throws Exception {
        entries.put(RelayHarness.A, new IuDirectory.Partner(RelayHarness.A, "Site A", true,
                RelayHarness.A_KEYS.publicKey(), RelayHarness.A_KEM.publicKey(), RelayHarness.relayUrl
                + "/iu/v1/queues/" + "a".repeat(43)));
        offline.store().addContact(RelayHarness.B, new boolean[1]);
        long peer = offline.store().contactOf(RelayHarness.B).orElseThrow().peerId();
        return offline.sendFile(new PeerId(peer), randomFile(dir.resolve("envoi/paquet-3.tar.zst.iu1"), 1000));
    }

    private static SignedMessage text(String body) {
        return SignedMessage.of(IuTransport.TEXT, RelayHarness.A, RelayHarness.B, body, Instant.now());
    }

    @Test
    void messagesReceivedWhileTheDirectoryIsFrozenWaitForItsNextReading() throws Exception {
        Box a = a(true);
        Box b = b(false);
        b.transport().redeliverEvery(Duration.ofMillis(50));
        b.transport().start();
        PeerId[] peers = pair(a, b);
        String bToA = RelayHarness.B + "→" + RelayHarness.A;

        directoryFrozen = true;
        refusals.put(bToA, "annuaire sans preuve de fraîcheur récente");
        b.transport().inbox().onMessage(text("annonce"));
        Thread.sleep(300);
        assertThat(b.all(TransportEvent.MessageReceived.class)).as("rien n'est remis tant qu'il est figé").isEmpty();
        assertThat(b.transport().store().received()).as("gardé sur disque").hasSize(1);

        refusals.clear();
        assertThat(b.await(TransportEvent.MessageReceived.class).text()).isEqualTo("annonce");
        assertThat(b.await(TransportEvent.MessageReceived.class).peer()).isEqualTo(peers[1]);

        // Émetteur absent de l'annuaire (pas encore lu au démarrage, par exemple) : gardé aussi.
        IuDirectory.Partner aEntry = entries.get(RelayHarness.A);
        entries.remove(RelayHarness.A);
        b.transport().store().addReceived(peers[1].value(), "gardé pendant l'absence", Instant.now());
        Thread.sleep(300);
        assertThat(b.transport().store().received()).hasSize(1);
        entries.put(RelayHarness.A, aEntry);
        b.await(TransportEvent.MessageReceived.class, m -> m.text().equals("gardé pendant l'absence"));

        // La lecture suivante révèle que l'accord est révoqué : le message gardé est écarté, jamais remis.
        for (int i = 0; i < 250 && !b.transport().store().received().isEmpty(); i++) {
            Thread.sleep(20); // le précédent, traité, est oublié
        }
        refusals.put(bToA, "annuaire sans preuve de fraîcheur récente");
        b.transport().inbox().onMessage(text("d'une box révoquée entre-temps"));
        assertThat(b.transport().store().received()).hasSize(1);
        directoryFrozen = false;
        for (int i = 0; i < 250 && !b.transport().store().received().isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(b.transport().store().received()).isEmpty();
        assertThat(b.all(TransportEvent.MessageReceived.class)).hasSize(2);
    }

    @Test
    void aFrozenDirectoryCreatesNoContact() throws Exception {
        a(false);
        Box b = b(false);
        directoryFrozen = true;
        refusals.put(RelayHarness.B + "→" + RelayHarness.A, "annuaire figé");

        b.transport().inbox().onMessage(text("premier contact"));

        assertThat(b.events()).isEmpty();
        assertThat(b.transport().store().received()).isEmpty();
    }

    @Test
    void anOfferThatCouldNotBeHandledIsMadeAgain() throws Exception {
        Box a = a(true);
        Box b = b(false);
        b.transport().redeliverEvery(Duration.ofMillis(50));
        java.util.concurrent.atomic.AtomicBoolean refused = new java.util.concurrent.atomic.AtomicBoolean(true);
        b.transport().subscribe(event -> event instanceof TransportEvent.FileOffered && refused.get()
                ? java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("annuaire figé"))
                : java.util.concurrent.CompletableFuture.completedFuture(null));
        b.transport().start();
        PeerId[] peers = pair(a, b);
        a.transport().sendFile(peers[0], randomFile(dir.resolve("envoi/paquet-7.tar.zst.iu1"), 1000));

        for (int i = 0; i < 600 && b.all(TransportEvent.FileOffered.class).size() < 3; i++) {
            Thread.sleep(20);
        }
        assertThat(b.all(TransportEvent.FileOffered.class)).as("proposé de nouveau tant qu'il est refusé")
                .hasSizeGreaterThanOrEqualTo(3).extracting(TransportEvent.FileOffered::fileId)
                .containsOnly(b.all(TransportEvent.FileOffered.class).getFirst().fileId());

        refused.set(false);
        Thread.sleep(300);
        int offers = b.all(TransportEvent.FileOffered.class).size();
        Thread.sleep(300);
        assertThat(b.all(TransportEvent.FileOffered.class)).as("traité : plus proposé").hasSize(offers);
    }

    @Test
    void theArrivalOfAFileIsSignalledAgainUntilItIsHandled() throws Exception {
        assertSignalledAgain(TransportEvent.FileReceived.class, dir.resolve("recu/paquet"));
    }

    @Test
    void theFailureOfAReceptionIsSignalledAgainUntilItIsHandled() throws Exception {
        assertSignalledAgain(TransportEvent.FileFailed.class,
                Files.createFile(dir.resolve("fichier")).resolve("paquet"));
    }

    /** L'écouteur échoue deux fois (base indisponible un instant) : l'événement est remis une troisième fois. */
    private void assertSignalledAgain(Class<? extends TransportEvent> type, Path target) throws Exception {
        Box a = a(false);
        Box b = b(false);
        AtomicInteger signalled = new AtomicInteger();
        for (Box box : List.of(a, b)) {
            box.transport().redeliverEvery(Duration.ofMillis(50));
            box.transport().addListener(event -> {
                if (type.isInstance(event) && signalled.incrementAndGet() < 3) {
                    throw new IllegalStateException("base indisponible");
                }
            });
            box.transport().start();
        }
        PeerId[] peers = pair(a, b);
        a.transport().sendFile(peers[0], randomFile(dir.resolve("envoi/paquet-1.tar.zst.iu1"), 1000));
        b.transport().receiveFile(b.await(TransportEvent.FileOffered.class).fileId(), target);
        for (int i = 0; i < 250 && signalled.get() < 3; i++) {
            Thread.sleep(20);
        }
        Thread.sleep(200);
        assertThat(signalled).hasValue(3);
    }

    @Test
    void theEndOfASendIsSignalledAgainUntilItIsHandled() throws Exception {
        assertSignalledAgain(TransportEvent.FileSent.class, dir.resolve("recu/paquet"));
    }

    @Test
    void aFailedReceptionIsSignalledAgainAfterARestart() throws Exception {
        Box a = a(true);
        Box b = b(true);
        PeerId[] peers = pair(a, b);
        a.transport().sendFile(peers[0], randomFile(dir.resolve("envoi/paquet-1.tar.zst.iu1"), 1000));
        long fileId = b.await(TransportEvent.FileOffered.class).fileId();
        b.transport().receiveFile(fileId, Files.createFile(dir.resolve("fichier")).resolve("paquet"));
        b.await(TransportEvent.FileFailed.class);
        b.transport().close(); // l'orchestrateur a pu être arrêté avant de traiter l'échec

        Box restarted = b(false);
        restarted.transport().catchUp();

        assertThat(restarted.await(TransportEvent.FileFailed.class).fileId()).isEqualTo(fileId);
    }

    @Test
    void aReceptionThatCannotBeSavedIsSignalledAsFailed() throws Exception {
        assertFailureSignalledWhenTheDiskIsFull(TransportEvent.Direction.RECEIVING, "receptions");
    }

    @Test
    void aSendThatCannotBeSavedIsSignalledAsFailed() throws Exception {
        assertFailureSignalledWhenTheDiskIsFull(TransportEvent.Direction.SENDING, "envois");
    }

    /** Plus aucun état de fichier enregistrable pendant le transfert : son échec ne l'est pas non plus. */
    private void assertFailureSignalledWhenTheDiskIsFull(TransportEvent.Direction direction, String folder)
            throws Exception {
        Box a = a(false);
        Box b = b(false);
        Box failing = direction == TransportEvent.Direction.SENDING ? a : b;
        failing.transport().addListener(event -> {
            if (event instanceof TransportEvent.FileProgress progress && progress.direction() == direction) {
                // Dossier à la place du fichier temporaire : cet état ne peut plus être écrit.
                blockWrites(dir.resolve(failing == a ? "a" : "b").resolve(folder), progress.fileId());
            }
        });
        a.transport().start();
        b.transport().start();
        PeerId[] peers = pair(a, b);
        a.transport().sendFile(peers[0], randomFile(dir.resolve("envoi/paquet-1.tar.zst.iu1"), 1000));
        if (direction == TransportEvent.Direction.RECEIVING) {
            b.transport().receiveFile(b.await(TransportEvent.FileOffered.class).fileId(), dir.resolve("recu/paquet"));
        }

        assertThat(failing.await(TransportEvent.FileFailed.class).reason()).isNotBlank();
    }

    private static void blockWrites(Path folder, long fileId) {
        try {
            Files.createDirectories(folder.resolve(fileId + ".json.tmp"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
