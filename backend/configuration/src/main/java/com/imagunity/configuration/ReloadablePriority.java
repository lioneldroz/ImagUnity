package com.imagunity.configuration;

import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.SeriesPriority;
import com.imagunity.rules.PriorityRules;
import com.imagunity.rules.PrioritySource;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Règles de priorité en vigueur : celles de la configuration centralisée, relues avant chaque empaquetage (un
 * changement s'applique sans redémarrage). Sans bloc de priorité central, toutes les séries ont la priorité par
 * défaut.
 */
public final class ReloadablePriority implements SeriesPriority, PrioritySource {

    private final Snapshot fallback;
    /** Règles de la configuration centralisée, si elle en fixe. */
    private volatile Supplier<Optional<Snapshot>> central = Optional::empty;

    /** Aucune règle, tant que la configuration centrale n'en fixe pas. */
    public ReloadablePriority(Clock clock) {
        this.fallback = new Snapshot(PriorityRules.NONE, "aucune règle centrale", clock.instant(), null);
    }

    /** Règles de la configuration centralisée (vide : elle n'en fixe pas). */
    public void central(Supplier<Optional<Snapshot>> central) {
        this.central = central;
    }

    @Override
    public Snapshot snapshot() {
        return central.get().orElse(fallback);
    }

    @Override
    public int of(List<ReceivedInstance> series) {
        return snapshot().rules().of(series);
    }
}
