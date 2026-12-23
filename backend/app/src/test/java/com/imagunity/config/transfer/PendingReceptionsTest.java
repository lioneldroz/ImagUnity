package com.imagunity.config.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.orchestration.PeerSecurity;
import com.imagunity.orchestration.ReceiveOrchestrator;
import com.imagunity.packaging.PackageReader;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PendingReceptionsTest {

    private final AtomicInteger attempts = new AtomicInteger();

    @Test
    void receptionsAreResumedWhileTheBoxRunsIncludingAfterARestart() throws InterruptedException {
        ReceiveOrchestrator receiver = new ReceiveOrchestrator(null, null, null, new PackageReader(1), null,
                Path.of("inbox"), 1, task -> attempts.incrementAndGet(), Runnable::run, Runnable::run,
                Clock.systemUTC(), PeerSecurity.none());
        PendingReceptions pending = new PendingReceptions(receiver, Duration.ofMillis(10));
        pending.stop(); // jamais démarré : sans effet

        for (int run = 0; run < 2; run++) {
            attempts.set(0);
            pending.start();
            for (int i = 0; i < 250 && attempts.get() < 2; i++) {
                Thread.sleep(20);
            }
            assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
            pending.stop();
            Thread.sleep(50);
            int stopped = attempts.get();
            Thread.sleep(100);
            assertThat(attempts).as("plus d'essai après l'arrêt").hasValue(stopped);
        }
    }
}
