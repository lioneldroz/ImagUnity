package com.imagunity.config.directory;

import com.imagunity.config.Phases;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.orchestration.PeerHandshake;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Lecture périodique de l'annuaire ({@link DirectorySync}), la première au démarrage, et tout de suite quand l'annuaire
 * réveille la box ({@link DirectoryWakeUp}). Démarre aussi la poignée de main avec les partenaires.
 */
final class DirectoryPolling implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(DirectoryPolling.class);

    /** Délai laissé à l'arrêt pour finir la lecture en cours. */
    private static final Duration FINISH = Duration.ofSeconds(10);

    private final Runnable sync;
    private final PeerHandshake handshake;
    private final DirectoryClient client;
    private final UUID boxId;
    private final Duration interval;
    /** Réveil en attente : un seul à la fois. */
    private final AtomicBoolean pending = new AtomicBoolean();
    private volatile ScheduledThreadPoolExecutor scheduler;
    private Thread wakeUp;

    DirectoryPolling(Runnable sync, PeerHandshake handshake, DirectoryClient client, UUID boxId, Duration interval) {
        this.sync = sync;
        this.handshake = handshake;
        this.client = client;
        this.boxId = boxId;
        this.interval = interval;
    }

    @Override
    public void start() {
        handshake.start();
        ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().name("annuaire").daemon().factory());
        s.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); // à l'arrêt, un réveil en attente est perdu
        s.scheduleWithFixedDelay(sync, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
        scheduler = s;
        pending.set(false);
        wakeUp = Thread.ofPlatform().name("annuaire-reveil").daemon()
                .start(new DirectoryWakeUp(client, boxId, () -> readNow(s)));
    }

    /** Réveil par l'annuaire : une lecture tout de suite. */
    private void readNow(ScheduledThreadPoolExecutor s) {
        if (!pending.compareAndSet(false, true)) {
            return;
        }
        try {
            s.execute(() -> {
                pending.set(false);
                sync.run();
            });
        } catch (RejectedExecutionException e) {
            pending.set(false); // box en cours d'arrêt
        }
    }

    /**
     * Arrête les lectures. Celle en cours finit sans être interrompue : H2 fermerait la base à toute la box si une
     * écriture l'était.
     */
    @Override
    public void stop() {
        wakeUp.interrupt();
        wakeUp = null;
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(FINISH.toSeconds(), TimeUnit.SECONDS)) {
                LOG.warn("Lecture de l'annuaire encore en cours après {} s : l'arrêt continue", FINISH.toSeconds());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        scheduler = null;
    }

    @Override
    public boolean isRunning() {
        return scheduler != null;
    }

    @Override
    public int getPhase() {
        return Phases.DIRECTORY;
    }
}
