package com.imagunity.transport.iu.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.imagunity.transport.iu.file.IuFileClient;
import com.imagunity.transport.iu.message.IuMsgClient;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** Réponses du relais lues avec une limite : un relais compromis n'épuise pas la mémoire de la box. */
class BoundedReadTest {

    @Test
    void aResponseLongerThanTheLimitIsAbandoned() throws IOException {
        assertThat(RelayHttp.bounded(new ByteArrayInputStream(new byte[16]), 16)).hasSize(16);
        assertThatThrownBy(() -> RelayHttp.bounded(new ByteArrayInputStream(new byte[17]), 16))
                .isInstanceOf(IOException.class).hasMessageContaining("trop longue");
    }

    /** Le délai d'une requête ne couvre que les en-têtes : un corps qui n'arrive plus est abandonné à part. */
    @Test
    void aResponseWhoseBodyNeverArrivesIsAbandoned() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        HttpServer silent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        silent.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        silent.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 1000);
            exchange.getResponseBody().write('[');
            exchange.getResponseBody().flush();
            try {
                end.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        silent.start();
        Duration before = RelayHarness.idleTimeout(Duration.ofMillis(300));
        try {
            URI relay = URI.create("http://127.0.0.1:" + silent.getAddress().getPort());
            PrivateKey key = CapabilityKeys.generate().getPrivate();
            IuMsgClient messages = new IuMsgClient(HttpClient.newHttpClient(), Clock.systemUTC());
            IuFileClient files = new IuFileClient(relay, HttpClient.newHttpClient(), Clock.systemUTC());
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertThatThrownBy(() -> messages.receive(relay, "file", key, Duration.ZERO))
                        .as("relève des messages").isInstanceOf(IOException.class).hasMessageContaining("muet");
                assertThatThrownBy(() -> files.state("morceau", key))
                        .as("requête simple").isInstanceOf(IOException.class).hasMessageContaining("muet");
                assertThat(Thread.currentThread().isInterrupted()).as("interruption du chien de garde effacée").isFalse();
            });
        } finally {
            RelayHarness.idleTimeout(before);
            end.countDown();
            silent.stop(0);
        }
    }

    @Test
    void aRefusalThatIsNotJsonKeepsItsText() {
        assertThat(RelayHttp.refused(502, "pas du json".getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("pas du json");
    }
}
