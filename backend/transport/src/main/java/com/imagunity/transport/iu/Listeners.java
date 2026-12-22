package com.imagunity.transport.iu;

import com.imagunity.transport.TransportEvent;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/** Abonnés aux événements du transport. */
final class Listeners {

    private static final System.Logger LOG = System.getLogger(Listeners.class.getName());

    private final List<Function<TransportEvent, CompletableFuture<Void>>> listeners = new CopyOnWriteArrayList<>();

    /** Écouteur qui a traité l'événement quand il rend la main. */
    void add(Consumer<TransportEvent> listener) {
        subscribe(event -> {
            listener.accept(event);
            return CompletableFuture.completedFuture(null);
        });
    }

    /** Écouteur qui rend la fin de son traitement. */
    void subscribe(Function<TransportEvent, CompletableFuture<Void>> listener) {
        listeners.add(listener);
    }

    /** Signale un événement à tous les écouteurs ; rend la fin de leur traitement, en échec si l'un d'eux échoue. */
    CompletableFuture<Void> emit(TransportEvent event) {
        List<CompletableFuture<Void>> handled = new ArrayList<>();
        for (Function<TransportEvent, CompletableFuture<Void>> listener : listeners) {
            CompletableFuture<Void> result;
            try {
                result = listener.apply(event);
            } catch (RuntimeException e) {
                result = CompletableFuture.failedFuture(e);
            }
            handled.add(result.whenComplete((done, failure) -> {
                if (failure != null) {
                    // Sans le contenu de l'événement : un message peut porter des données d'examen.
                    LOG.log(Level.WARNING, "Écouteur du transport en échec sur " + event.getClass().getSimpleName(),
                            failure);
                }
            }));
        }
        return CompletableFuture.allOf(handled.toArray(new CompletableFuture<?>[0]));
    }
}
