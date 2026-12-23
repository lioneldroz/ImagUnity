package com.imagunity.api.transfer;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Diffusion des changements aux consoles connectées (Server-Sent Events).
 *
 * <p>Chaque événement porte un nom ({@code transfer}, {@code inbound}) et la vue JSON de l'objet modifié.
 * La console s'en sert pour rafraîchir ses listes ; elle se reconnecte d'elle-même si le flux se coupe.
 *
 * <p>Chaque console a son fil d'envoi : une console qui ne lit plus (PC en veille) ne retient ni l'orchestrateur, qui
 * publie, ni les autres consoles. Trop en retard, elle est oubliée ; elle se reconnectera et relira ses listes.
 *
 * <p>À l'arrêt de la box, les flux sont fermés avant l'arrêt du serveur web, qui sinon attendrait leur fin
 * (arrêt gracieux) ; les consoles se reconnecteront au redémarrage.
 */
@Component
public class ConsoleEvents implements SmartLifecycle {

    private static final System.Logger LOG = System.getLogger(ConsoleEvents.class.getName());

    /** Au-delà, le flux est fermé et la console se reconnecte : évite d'accumuler des flux morts. */
    static final Duration TIMEOUT = Duration.ofMinutes(30);

    /** Événements en attente pour une console, au-delà desquels elle est oubliée. */
    private static final int MAX_LATE = 1000;

    /** Une console connectée, et son fil d'envoi. */
    private record Console(SseEmitter emitter, Executor sender) {
    }

    private final List<Console> consoles = new CopyOnWriteArrayList<>();
    private final Supplier<Executor> senders;
    private volatile boolean running;
    /**
     * Vrai après {@link #stop()} : la console qui se reconnecte pendant l'arrêt de la box reçoit un flux aussitôt
     * fermé. Sans cela, ce flux resterait ouvert 30 minutes et retarderait d'autant l'arrêt du serveur web.
     */
    private boolean stopped;

    public ConsoleEvents() {
        this(ConsoleEvents::newSender);
    }

    /** @param senders donne à chaque console son fil d'envoi, qui garde l'ordre des événements */
    ConsoleEvents(Supplier<Executor> senders) {
        this.senders = senders;
    }

    /** Un seul fil, arrêté dès qu'il n'a plus rien à envoyer. */
    private static Executor newSender() {
        return new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_LATE),
                Thread.ofVirtual().name("console-sse-", 0).factory());
    }

    /** Ouvre un flux pour une console. */
    public SseEmitter subscribe() {
        SseEmitter emitter = newEmitter();
        Console console = new Console(emitter, senders.get());
        synchronized (this) { // même verrou que stop() : aucun flux ne s'inscrit entre la purge et l'arrêt
            if (stopped) {
                emitter.complete();
                return emitter;
            }
            consoles.add(console);
        }
        emitter.onCompletion(() -> consoles.remove(console));
        emitter.onTimeout(() -> consoles.remove(console));
        emitter.onError(e -> consoles.remove(console));
        send(console, "ready", "");
        return emitter;
    }

    SseEmitter newEmitter() {
        return new SseEmitter(TIMEOUT.toMillis());
    }

    /** Envoie un événement à toutes les consoles connectées ; les flux fermés sont oubliés. */
    public void publish(String name, Object data) {
        for (Console console : consoles) {
            try {
                console.sender().execute(() -> send(console, name, data));
            } catch (RejectedExecutionException e) {
                LOG.log(Level.DEBUG, "Console trop en retard, oubliée");
                close(console);
            }
        }
    }

    @Override
    public synchronized void start() {
        stopped = false;
        running = true;
    }

    /** Ferme les flux ouverts : appelé avant l'arrêt du serveur web (phase la plus haute). */
    @Override
    public synchronized void stop() {
        running = false;
        stopped = true;
        consoles.forEach(this::close);
    }

    /** Ferme le flux d'une console sans attendre : un envoi bloqué retient la fermeture. */
    private void close(Console console) {
        consoles.remove(console);
        Thread.startVirtualThread(console.emitter()::complete);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    int subscribers() {
        return consoles.size();
    }

    private void send(Console console, String name, Object data) {
        try {
            console.emitter().send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException e) {
            LOG.log(Level.DEBUG, "Flux de console fermé", e);
            consoles.remove(console);
        }
    }
}
