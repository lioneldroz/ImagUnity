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
 * changement s'applique sans redémarrage). Sans bloc de priorité central, les règles de repli : aucune règle, toutes
 * les séries à la priorité par défaut.
 */
public final class ReloadablePriority implements SeriesPriority, PrioritySource {

    private final Snapshot fallback;
    /** Règles de la configuration centralisée, si elle en fixe. */
    private volatile Supplier<Optional<Snapshot>> central = Optional::empty;

    private ReloadablePriority(PriorityRules rules, String source, Clock clock) {
        this.fallback = new Snapshot(rules, source, clock.instant(), null);
    }

    /** Sans règle : toutes les séries à la priorité par défaut, tant que la configuration centrale n'en fixe pas. */
    public static ReloadablePriority none(Clock clock) {
        return new ReloadablePriority(new PriorityRules(SeriesPriority.DEFAULT, List.of()), "aucune règle centrale",
                clock);
    }

    /** Règles de repli fixées (tests). */
    public static ReloadablePriority fixed(PriorityRules rules, Clock clock) {
        return new ReloadablePriority(rules, rules.rules().isEmpty() ? "aucune règle" : "configuration", clock);
    }

    @Override
    public Snapshot snapshot() {
        return state();
    }

    /** Règles de la configuration centralisée (vide : règles de repli). */
    public void central(Supplier<Optional<Snapshot>> central) {
        this.central = central;
    }

    /** Règles en vigueur : celles de la configuration centralisée, sinon celles de repli. */
    public Snapshot state() {
        return central.get().orElse(fallback);
    }

    @Override
    public int of(List<ReceivedInstance> series) {
        return state().rules().of(series);
    }
}
