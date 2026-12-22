package com.imagunity.transport.iu;

import com.imagunity.transport.iu.relay.Threads;
import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Transferts de fichiers en cours : un fil par fichier, un seul travail à la fois pour un même fichier. */
final class Transfers {

    private static final System.Logger LOG = System.getLogger(Transfers.class.getName());

    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** Lance un travail sur ce fichier ; sans effet s'il en a déjà un, ou à la fermeture. */
    void launch(long fileId, Runnable work) {
        launch(fileId, work, () -> { });
    }

    /**
     * Comme {@link #launch(long, Runnable)}.
     *
     * @param afterwards appelé à la fin du travail, une fois le fichier libre pour un autre ; pas à la fermeture
     */
    void launch(long fileId, Runnable work, Runnable afterwards) {
        if (closed || !running.add(fileId)) {
            return;
        }
        Thread thread = Thread.ofVirtual().name("iu-transfert-" + fileId).unstarted(() -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, "Transfert IU-T " + fileId + " interrompu", e);
            } finally {
                running.remove(fileId);
                workers.remove(Thread.currentThread());
                if (!closed) {
                    afterwards.run();
                }
            }
        });
        workers.add(thread);
        thread.start();
    }

    boolean running(long fileId) {
        return running.contains(fileId);
    }

    boolean busy() {
        return !running.isEmpty();
    }

    /** Vrai pendant l'arrêt de la box : un travail interrompu reprendra au démarrage, ce n'est pas un échec. */
    boolean closed() {
        return closed;
    }

    /** Annonce la fermeture : plus aucun travail n'est lancé. */
    void closing() {
        closed = true;
    }

    /** Interrompt les travaux en cours et attend leur fin. */
    void stop() {
        closing();
        Threads.stop(List.copyOf(workers), Threads.STOP_WAIT);
    }
}
