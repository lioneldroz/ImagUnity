package com.imagunity.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.SerialMemory;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.PeerHandshake;
import com.imagunity.transport.DisabledTransport;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.context.SmartLifecycle;

/** Arrêt de la lecture périodique de l'annuaire. */
class DirectoryLifecycleTest {

    @Test
    void stoppingLetsTheReadingInProgressFinish() throws Exception {
        // Interrompue pendant une écriture, elle ferait fermer la base H2 à toute la box.
        CountDownLatch reading = new CountDownLatch(1);
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        try (ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>()) {
            @Override
            public void execute(Runnable task) {
                if (!Thread.currentThread().getName().equals("annuaire")) {
                    return; // démarrage de la poignée de main
                }
                reading.countDown();
                try {
                    Thread.sleep(300);
                    interrupted.complete(false);
                } catch (InterruptedException e) {
                    interrupted.complete(true);
                }
            }
        }) {
            Clock clock = Clock.systemUTC();
            HybridKeyPair organization = HybridKeyPair.generate();
            BoxIdentity identity = new BoxIdentity(UUID.randomUUID(), HybridKeyPair.generate());
            LocalDirectory directory = new LocalDirectory(new EntryVerifier("chu", organization.publicKey(),
                    SerialMemory.inMemory(), clock), null, clock);
            SmartLifecycle lifecycle = new DirectoryConfiguration().directoryLifecycle(directory,
                    new DirectoryClient(URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1)),
                    new PeerHandshake(null, new DisabledTransport(), identity, directory, executor, clock,
                            Duration.ofHours(1)),
                    new DirectoryProperties(null, null, null, null, Duration.ofMinutes(5)), executor, null, identity,
                    null, null, new KeyFiles.OrganizationPublicKey(
                            null, "chu", organization.publicKey().encoded(), null), clock);
            lifecycle.start();
            assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();

            lifecycle.stop();

            assertThat(lifecycle.isRunning()).isFalse();
            assertThat(interrupted).as("lecture finie avant la suite de l'arrêt").isDone();
            assertThat(interrupted.join()).as("lecture interrompue").isFalse();
        }
    }
}
