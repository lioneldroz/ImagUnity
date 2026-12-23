package com.imagunity.config.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.domain.transfer.HistoryPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class HistoryPurgeTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    private final List<Instant> purges = new ArrayList<>();
    private final List<Instant> packetPurges = new ArrayList<>();
    private Optional<HistoryPolicy> policy = Optional.of(HistoryPolicy.DEFAULT);
    private Instant now = Instant.parse("2026-12-01T10:00:00Z");
    private int remaining;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return PARIS;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private final HistoryPurge purge = purge((before, limit) -> {
        purges.add(before);
        int done = Math.min(limit, remaining);
        remaining -= done;
        return CompletableFuture.completedFuture(done);
    });

    private HistoryPurge purge(HistoryPurge.Step step) {
        return new HistoryPurge(() -> policy, List.of(step), (before, limit) -> {
            packetPurges.add(before);
            return CompletableFuture.completedFuture(packetPurges.size() < 3 ? limit : 0);
        }, clock, PARIS, Duration.ofMillis(10), Duration.ZERO);
    }

    private int purgesAt(String instant) {
        now = Instant.parse(instant);
        purges.clear();
        purge.check();
        return purges.size();
    }

    @Test
    void onceAfterTheStartThenEveryDayAtTheLocalTime() {
        assertThat(purgesAt("2026-12-01T10:00:00Z")).as("arrêtée à 3 h, peut-être").isEqualTo(1);
        assertThat(purges).containsExactly(Instant.parse("2025-12-01T10:00:00Z"));
        assertThat(purgesAt("2026-12-01T10:01:00Z")).isZero();
        assertThat(purgesAt("2026-12-02T01:59:00Z")).as("2 h 59 à Paris").isZero();
        assertThat(purgesAt("2026-12-02T02:00:00Z")).as("3 h à Paris").isEqualTo(1);
        assertThat(purgesAt("2026-12-02T02:01:00Z")).isZero();
        assertThat(purgesAt("2026-12-03T02:00:30Z")).isEqualTo(1);
    }

    @Test
    void aChangeOfPolicyWaitsForTheNextPurgeTime() {
        purgesAt("2026-12-01T10:00:00Z");
        policy = Optional.of(new HistoryPolicy(30, LocalTime.of(9, 0)));
        assertThat(purgesAt("2026-12-01T10:01:00Z")).as("9 h est déjà passé").isZero();
        assertThat(purgesAt("2026-12-02T08:00:00Z")).isEqualTo(1);
        assertThat(purges).containsExactly(Instant.parse("2026-11-02T08:00:00Z"));
    }

    @Test
    void nothingIsPurgedWhileThePolicyIsUnknown() {
        policy = Optional.empty();
        assertThat(purgesAt("2026-12-01T10:00:00Z")).isZero();
        policy = Optional.of(HistoryPolicy.DEFAULT);
        assertThat(purgesAt("2026-12-01T12:00:00Z")).isEqualTo(1);
        policy = Optional.empty();
        assertThat(purgesAt("2026-12-02T02:00:00Z")).as("annuaire injoignable à l'heure prévue").isZero();
        policy = Optional.of(HistoryPolicy.DEFAULT);
        assertThat(purgesAt("2026-12-02T06:00:00Z")).as("dès son retour").isEqualTo(1);
    }

    @Test
    void batchesFollowEachOtherUntilNothingIsLeft() {
        remaining = 2 * HistoryPurge.BATCH + 3;
        assertThat(purgesAt("2026-12-01T10:00:00Z")).isEqualTo(3);
        assertThat(remaining).isZero();
        assertThat(purges).as("même date pour tous les lots").containsOnly(purges.getFirst());
        assertThat(packetPurges).as("puis les paquets reçus").hasSize(3).containsOnly(purges.getFirst());
    }

    @Test
    void aFailureWaitsForTheNextDay() {
        int[] attempts = {0};
        HistoryPurge failing = purge((before, limit) -> {
            attempts[0]++;
            return CompletableFuture.failedFuture(new IllegalStateException("base indisponible"));
        });
        failing.check();
        now = now.plusSeconds(60);
        failing.check();
        assertThat(attempts[0]).isEqualTo(1);
        now = now.plus(Duration.ofDays(1));
        failing.check();
        assertThat(attempts[0]).isEqualTo(2);
    }

    @Test
    void aStopInterruptsTheWaitForABatch() throws InterruptedException {
        CompletableFuture<Integer> never = new CompletableFuture<>();
        List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
        HistoryPurge waiting = purge((before, limit) -> {
            threads.add(Thread.currentThread());
            return never;
        });
        waiting.stop(); // jamais démarré : sans effet
        waiting.start();
        for (int i = 0; i < 250 && threads.isEmpty(); i++) {
            Thread.sleep(20);
        }
        waiting.stop();
        threads.getFirst().join(5000);
        assertThat(threads.getFirst().isAlive()).isFalse();
    }
}
