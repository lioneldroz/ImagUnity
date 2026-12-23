package com.imagunity.release;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Corps d'une réponse HTTP lu en un temps limité. Le délai d'une requête du JDK s'arrête aux en-têtes : sans cette
 * limite, un serveur qui se tait au milieu d'un fichier retiendrait la box sans fin, démarrage compris.
 */
final class TimedInputStream extends FilterInputStream {

    /**
     * Limites d'une lecture.
     *
     * @param silence durée la plus longue sans rien recevoir
     * @param total   durée la plus longue de toute la lecture, pour un serveur qui n'envoie qu'au compte-gouttes
     */
    record Limits(Duration silence, Duration total) {
    }

    private final ScheduledExecutorService watch = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("delai-telechargement").factory());
    private final Limits limits;
    private final long start = System.nanoTime();
    private volatile long lastRead = start;
    private volatile boolean expired;

    TimedInputStream(InputStream in, Limits limits) {
        super(in);
        this.limits = limits;
        long period = Math.max(1, limits.silence().toMillis() / 10);
        watch.scheduleWithFixedDelay(this::check, period, period, TimeUnit.MILLISECONDS);
    }

    /** Ferme le corps passé le délai : la lecture en attente se termine aussitôt. */
    private void check() {
        long now = System.nanoTime();
        if (now - lastRead > limits.silence().toNanos() || now - start > limits.total().toNanos()) {
            expired = true;
            try {
                in.close();
            } catch (IOException e) {
                // la lecture en attente échoue de toute façon
            }
        }
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        int read;
        try {
            read = super.read(bytes, offset, length);
        } catch (IOException e) {
            throw expired ? tooSlow() : e;
        }
        if (expired) {
            throw tooSlow();
        }
        lastRead = System.nanoTime();
        return read;
    }

    private static IOException tooSlow() {
        return new IOException("Serveur muet ou trop lent : téléchargement abandonné");
    }

    @Override
    public void close() throws IOException {
        watch.shutdownNow();
        super.close();
    }
}
