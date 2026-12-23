package com.imagunity.config.transfer;

import com.imagunity.orchestration.ReceiveOrchestrator;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Fait renvoyer de temps en temps les accusés qui n'ont pas pu partir ({@link ReceiveOrchestrator#sendPendingAcks}). */
final class PendingAcks {

    private final ReceiveOrchestrator receiver;
    private final Duration every;
    private ScheduledExecutorService timer;

    PendingAcks(ReceiveOrchestrator receiver, Duration every) {
        this.receiver = receiver;
        this.every = every;
    }

    synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("accuses").daemon().factory());
        timer.scheduleWithFixedDelay(receiver::sendPendingAcks, every.toMillis(), every.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }
}
