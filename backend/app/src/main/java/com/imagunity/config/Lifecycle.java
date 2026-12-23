package com.imagunity.config;

import org.springframework.context.SmartLifecycle;

/**
 * Étape du démarrage et de l'arrêt de la box. Les étapes démarrent dans l'ordre des phases et s'arrêtent dans l'ordre
 * inverse.
 */
public final class Lifecycle implements SmartLifecycle {

    private final int phase;
    private final Runnable onStart;
    private final Runnable onStop;
    private volatile boolean running;

    public Lifecycle(int phase, Runnable onStart, Runnable onStop) {
        this.phase = phase;
        this.onStart = onStart;
        this.onStop = onStop;
    }

    /** Étape sans rien à arrêter. */
    public Lifecycle(int phase, Runnable onStart) {
        this(phase, onStart, () -> { });
    }

    @Override
    public void start() {
        onStart.run();
        running = true;
    }

    @Override
    public void stop() {
        onStop.run();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return phase;
    }
}
