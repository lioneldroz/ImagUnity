package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.HybridKeyPair;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Boîte d'envoi : une file qui ne répond pas ne retarde pas les autres. */
class IuOutboxTest {

    @TempDir
    Path dir;

    @Test
    void aQueueThatDoesNotAnswerDoesNotDelayLaterMessagesForOthers() throws Exception {
        UUID slow = UUID.randomUUID();
        UUID quick = UUID.randomUUID();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> deposited = new CopyOnWriteArrayList<>();
        HttpServer relay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        relay.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        relay.createContext("/iu/v1/queues", exchange -> {
            String content = new String(exchange.getRequestBody().readAllBytes());
            if (content.startsWith("lent-1")) {
                blocked.countDown();
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            deposited.add(content);
            byte[] body = "{\"messageId\":\"m\"}".getBytes();
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        relay.start();
        String base = "http://127.0.0.1:" + relay.getAddress().getPort() + "/iu/v1/queues/";
        IuStore store = new IuStore(dir);
        try (IuOutbox outbox = new IuOutbox(store, new IuMsgClient(HttpClient.newHttpClient(), Clock.systemUTC()),
                UUID.randomUUID(), HybridKeyPair.generate(),
                id -> List.of(QueueAddress.parse(base + (id.equals(slow) ? "l" : "r").repeat(43))),
                Clock.systemUTC(), Duration.ofDays(1))) {
            outbox.start();
            outbox.enqueue(slow, "lent-1".getBytes());
            assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();
            // Confiés pendant que le premier dépôt attend une réponse.
            outbox.enqueue(slow, "lent-2".getBytes());
            outbox.enqueue(quick, "rapide".getBytes());
            await(deposited, 1);
            assertThat(deposited).as("sans attendre la file lente").containsExactly("rapide");

            release.countDown();
            await(deposited, 3);
            assertThat(deposited).as("ordre gardé dans la file lente, sans doublon")
                    .containsExactly("rapide", "lent-1", "lent-2");
        } finally {
            release.countDown();
            relay.stop(0);
        }
        assertThat(store.pending()).isEmpty();
    }

    private static void await(List<String> deposited, int count) throws InterruptedException {
        for (int i = 0; i < 400 && deposited.size() < count; i++) {
            Thread.sleep(20);
        }
    }
}
