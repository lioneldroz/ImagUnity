package com.imagunity.config.transfer;

import com.imagunity.orchestration.ReceiveOrchestrator;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Fait reprendre régulièrement les réceptions en attente ({@link ReceiveOrchestrator#resumePending}). */
final class PendingReceptions {

    private final ReceiveOrchestrator receiver;
    private final Duration every;
    private ScheduledExecutorService timer;

    PendingReceptions(ReceiveOrchestrator receiver, Duration every) {
        this.receiver = receiver;
        this.every = every;
    }

    synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("reprise").daemon().factory());
        timer.scheduleWithFixedDelay(receiver::resumePending, every.toMillis(), every.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }
}
