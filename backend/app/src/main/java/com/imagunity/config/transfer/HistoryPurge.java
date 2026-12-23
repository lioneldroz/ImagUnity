package com.imagunity.config.transfer;

import com.imagunity.domain.transfer.HistoryPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Efface chaque jour l'historique des transferts plus ancien que la durée fixée par la configuration centrale.
 *
 * <p>À l'heure prévue ; et une fois après le démarrage, car la box a pu être arrêtée à cette heure. Sans durée connue
 * ({@code policy} vide), rien n'est effacé : la purge attend.
 */
final class HistoryPurge {

    /** Efface au plus {@code limit} éléments antérieurs à {@code before} ; en rend le nombre. */
    @FunctionalInterface
    interface Step {
        CompletableFuture<Integer> purge(Instant before, int limit);
    }

    /**
     * Transferts effacés d'un coup : les étapes des transferts en cours attendent la fin du lot. Mesuré sur une base de
     * 1 Go, avec 500 instances par transfert : 0,5 s pour 100 transferts, 2,7 s pour 500.
     */
    static final int BATCH = 100;

    private static final Logger LOG = LoggerFactory.getLogger(HistoryPurge.class);

    private final Supplier<Optional<HistoryPolicy>> policy;
    private final List<Step> transfers;
    private final Step packets;
    private final Clock clock;
    private final ZoneId zone;
    private final Duration every;
    private final Duration pause;
    private ScheduledExecutorService timer;
    /** Dernier passage où la durée était connue ; {@code null} : aucun depuis le démarrage. */
    private Instant lastCheck;

    /**
     * @param policy    durée et heure en vigueur ; vide si elles ne sont pas connues avec certitude
     * @param transfers purges des transferts, envoyés puis reçus
     * @param packets   purge des paquets reçus, qui n'est pas comptée dans le journal
     * @param zone      fuseau de l'heure de purge
     * @param every     intervalle entre deux regards sur l'heure
     * @param pause     répit laissé aux transferts en cours entre deux lots
     */
    HistoryPurge(Supplier<Optional<HistoryPolicy>> policy, List<Step> transfers, Step packets, Clock clock,
                 ZoneId zone, Duration every, Duration pause) {
        this.policy = policy;
        this.transfers = List.copyOf(transfers);
        this.packets = packets;
        this.clock = clock;
        this.zone = zone;
        this.every = every;
        this.pause = pause;
    }

    synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("historique").daemon().factory());
        timer.scheduleWithFixedDelay(this::check, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }

    synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }

    /** Purge si l'heure prévue est passée depuis le dernier regard. */
    void check() {
        try {
            Optional<HistoryPolicy> current = policy.get();
            if (current.isEmpty()) {
                return;
            }
            Instant now = clock.instant();
            boolean due = lastCheck == null || lastCheck.isBefore(lastPurgeTime(now, current.get()));
            lastCheck = now;
            if (due) {
                purge(now, current.get().keepDays());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // arrêt de la box : la suite au prochain démarrage
        } catch (ExecutionException | RuntimeException e) {
            LOG.warn("Purge de l'historique interrompue, reprise au prochain passage quotidien", e);
        }
    }

    private Instant lastPurgeTime(Instant now, HistoryPolicy current) {
        ZonedDateTime local = now.atZone(zone);
        ZonedDateTime today = local.toLocalDate().atTime(current.purgeAt()).atZone(zone);
        return (today.isAfter(local) ? local.toLocalDate().minusDays(1).atTime(current.purgeAt()).atZone(zone) : today)
                .toInstant();
    }

    private void purge(Instant now, int keepDays) throws InterruptedException, ExecutionException {
        Instant before = now.minus(Duration.ofDays(keepDays));
        long total = 0;
        try {
            for (Step step : transfers) {
                int done;
                do {
                    done = batch(step, before);
                    total += done;
                } while (done == BATCH);
            }
        } finally {
            if (total > 0) {
                LOG.info("Historique : {} transfert(s) de plus de {} jours effacé(s)", total, keepDays);
            }
        }
        while (batch(packets, before) == BATCH) {
            // lot suivant
        }
    }

    private int batch(Step step, Instant before) throws InterruptedException, ExecutionException {
        int done = step.purge(before, BATCH).get();
        Thread.sleep(pause);
        return done;
    }
}
