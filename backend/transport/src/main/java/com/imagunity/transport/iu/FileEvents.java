package com.imagunity.transport.iu;

import com.imagunity.transport.TransportEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fins de transfert de fichier (reçu, envoyé, en échec), signalées de nouveau tant que l'orchestrateur n'a pas pu les
 * traiter, un jour au plus : sans cela, une panne passagère de sa base laisserait le transfert en attente.
 */
final class FileEvents {

    /** Dernière fin signalée d'un fichier, que l'orchestrateur n'a pas traitée. */
    private record Unhandled(TransportEvent event, Runnable onHandled, Instant since) {
    }

    private final Listeners listeners;
    private final Clock clock;
    private final Map<Long, Unhandled> unhandled = new ConcurrentHashMap<>();

    FileEvents(Listeners listeners, Clock clock) {
        this.listeners = listeners;
        this.clock = clock;
    }

    void emit(long fileId, TransportEvent event) {
        emit(fileId, event, () -> { });
    }

    /** @param onHandled appelé une fois l'événement traité par tous les écouteurs */
    void emit(long fileId, TransportEvent event, Runnable onHandled) {
        emit(fileId, new Unhandled(event, onHandled, clock.instant()));
    }

    private void emit(long fileId, Unhandled signalled) {
        unhandled.remove(fileId);
        listeners.emit(signalled.event()).whenComplete((done, failure) -> {
            if (failure != null) {
                unhandled.putIfAbsent(fileId, signalled);
            } else {
                signalled.onHandled().run();
            }
        });
    }

    /** Signale de nouveau les fins non traitées, sauf celles de plus d'un jour. */
    void emitAgain() {
        Instant limit = clock.instant().minus(Inbox.REDELIVER_FOR);
        Map.copyOf(unhandled).forEach((fileId, signalled) -> {
            if (signalled.since().isBefore(limit)) {
                unhandled.remove(fileId);
            } else {
                emit(fileId, signalled);
            }
        });
    }
}
