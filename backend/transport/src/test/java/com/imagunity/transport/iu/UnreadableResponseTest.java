package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.imagunity.transport.iu.relay.CapabilityKeys;
import com.imagunity.transport.iu.relay.Retry;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Un proxy placé devant le relais répond « créé », mais avec une page HTML. */
class UnreadableResponseTest {

    private static final UUID SELF = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final HybridKeyPair KEYS = HybridKeyPair.generate();
    private static final HybridKemKeyPair KEM = HybridKemKeyPair.generate();

    @TempDir
    Path dir;
    private HttpServer proxy;
    private URI relay;
    private final Retry quick = new Retry(Duration.ofSeconds(1), Duration.ofSeconds(1), d -> { });

    @BeforeEach
    void startProxy() throws IOException {
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] page = "<html>Bienvenue</html>".getBytes();
            exchange.sendResponseHeaders(201, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });
        proxy.start();
        relay = URI.create("http://127.0.0.1:" + proxy.getAddress().getPort());
    }

    @AfterEach
    void stopProxy() {
        proxy.stop(0);
    }

    @Test
    void itIsANetworkErrorSoThatTheCallIsRetried() {
        IuMsgClient client = new IuMsgClient(HttpClient.newHttpClient(), Clock.systemUTC());
        assertThatThrownBy(() -> client.createQueue(relay, SELF, KEYS, CapabilityKeys.generate().getPublic(), null))
                .isInstanceOf(IOException.class).hasMessageStartingWith("Réponse illisible du relais");
    }

    @Test
    void aSendIsReportedAsFailedInsteadOfStayingPending() throws Exception {
        IuDirectory directory = new IuDirectory() {
            @Override
            public Optional<Partner> partner(UUID boxId) {
                return Optional.of(new Partner(boxId, "Site", true, KEYS.publicKey(), KEM.publicKey(),
                        relay + "/iu/v1/queues/" + "a".repeat(43)));
            }

            @Override
            public Optional<Partner> byAddress(String address) {
                return Optional.empty();
            }
        };
        List<TransportEvent> events = new CopyOnWriteArrayList<>();
        try (IuTransport transport = new IuTransport(new IuTransport.Settings(relay, dir.resolve("etat"),
                Duration.ofHours(1), 1, Duration.ofDays(8)), SELF, KEYS, KEM, directory, HttpClient.newHttpClient(),
                Clock.systemUTC(), quick)) {
            transport.addListener(events::add);
            long peer = transport.store().addContact(OTHER, new boolean[1]).peerId();
            long fileId = transport.sendFile(new PeerId(peer), Files.write(dir.resolve("paquet"), new byte[1000]));
            for (int i = 0; i < 500 && events.isEmpty(); i++) {
                Thread.sleep(20);
            }
            assertThat(events).singleElement().isInstanceOfSatisfying(TransportEvent.FileFailed.class, failed -> {
                assertThat(failed.fileId()).isEqualTo(fileId);
                assertThat(failed.reason()).contains("Réponse illisible du relais");
            });
            assertThat(transport.store().outgoing(fileId)).isEmpty();
        }
    }
}
