package com.imagunity.api.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class ConsoleEventsTest {

    /** Flux qui garde les événements envoyés, ou échoue à la demande. */
    static final class RecordingEmitter extends SseEmitter {
        final List<Set<?>> sent = new ArrayList<>();
        boolean broken;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (broken) {
                throw new IOException("console partie");
            }
            sent.add(builder.build());
        }
    }

    private final List<RecordingEmitter> created = new ArrayList<>();
    private final ConsoleEvents events = new ConsoleEvents(() -> Runnable::run) {
        @Override
        SseEmitter newEmitter() {
            RecordingEmitter emitter = new RecordingEmitter();
            created.add(emitter);
            return emitter;
        }
    };

    private static String text(Set<?> event) {
        StringBuilder text = new StringBuilder();
        event.forEach(part -> text.append(part instanceof org.springframework.http.server.DelegatingServerHttpResponse
                ? "" : String.valueOf(part instanceof SseEmitter.DataWithMediaType d ? d.getData() : part)));
        return text.toString();
    }

    @Test
    void subscriberReceivesReadyThenPublishedEvents() {
        events.subscribe();

        events.publish("transfer", "état");

        RecordingEmitter emitter = created.getFirst();
        assertThat(events.subscribers()).isEqualTo(1);
        assertThat(emitter.sent).hasSize(2);
        assertThat(text(emitter.sent.get(0))).contains("event:ready");
        assertThat(text(emitter.sent.get(1))).contains("event:transfer").contains("état");
    }

    @Test
    void brokenStreamsAreForgotten() {
        events.subscribe();
        events.subscribe();
        created.getFirst().broken = true;

        events.publish("inbound", "x");

        assertThat(events.subscribers()).isEqualTo(1);
        assertThat(created.get(1).sent).hasSize(2);
    }

    @Test
    void completedStreamIsForgottenOnNextSend() {
        ConsoleEvents real = new ConsoleEvents(() -> Runnable::run);
        SseEmitter emitter = real.subscribe();
        emitter.complete();

        real.publish("transfer", "x");

        assertThat(real.subscribers()).isZero();
    }

    @Test
    void publishingWithoutSubscriberDoesNothing() {
        List<Runnable> tasks = new ArrayList<>();
        ConsoleEvents idle = new ConsoleEvents(() -> tasks::add);

        idle.publish("transfer", "x");

        assertThat(tasks).isEmpty();
        assertThat(new ConsoleEvents().subscribe()).isNotNull();
    }

    @Test
    void stopClosesEveryStream() {
        events.start();
        events.subscribe();
        events.subscribe();
        assertThat(events.isRunning()).isTrue();

        events.stop();

        assertThat(events.isRunning()).isFalse();
        assertThat(events.subscribers()).isZero();
    }

    @Test
    void aConsoleReconnectingDuringShutdownGetsAClosedStream() {
        events.start();
        events.stop();

        events.subscribe(); // la console se reconnecte pendant l'arrêt de la box

        assertThat(events.subscribers()).as("flux fermé aussitôt, pas gardé").isZero();
        assertThat(created).singleElement().satisfies(e -> assertThat(e.sent).as("rien envoyé").isEmpty());

        events.start(); // redémarrage du contexte
        events.subscribe();
        assertThat(events.subscribers()).isEqualTo(1);
    }

    @Test
    @Timeout(20)
    void aConsoleThatStopsReadingDoesNotBlockTheOthers() throws Exception {
        int count = 3 * 1000;
        CountDownLatch asleep = new CountDownLatch(1);
        CountDownLatch received = new CountDownLatch(count);
        AtomicInteger opened = new AtomicInteger();
        ConsoleEvents several = new ConsoleEvents() {
            @Override
            SseEmitter newEmitter() {
                boolean mute = opened.getAndIncrement() == 0;
                return new SseEmitter() {
                    @Override
                    public void send(SseEventBuilder builder) {
                        if (text(builder.build()).contains("event:ready")) {
                            return;
                        }
                        if (mute) {
                            try {
                                asleep.await(); // comme un envoi vers un PC en veille, tampons pleins
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        } else {
                            received.countDown();
                        }
                    }
                };
            }
        };
        several.subscribe();
        several.subscribe();

        for (int i = 0; i < count; i++) {
            several.publish("transfer", i);
            if (i % 500 == 0) {
                Thread.sleep(20); // la console active suit
            }
        }

        assertThat(received.await(5, TimeUnit.SECONDS)).as("la console active reçoit tout").isTrue();
        assertThat(several.subscribers()).as("la console muette est oubliée : elle se reconnectera").isEqualTo(1);
        several.stop();
        asleep.countDown();
    }
}
