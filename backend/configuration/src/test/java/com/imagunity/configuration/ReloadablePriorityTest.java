package com.imagunity.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.rules.DicomCondition;
import com.imagunity.rules.PriorityRule;
import com.imagunity.rules.PriorityRules;
import com.imagunity.rules.PrioritySource;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Règles de priorité en vigueur : celles de la configuration centralisée, sinon aucune. */
class ReloadablePriorityTest {

    private final Clock clock = Clock.systemUTC();

    @Test
    void withoutCentralRulesEverySeriesHasTheDefaultPriority() {
        ReloadablePriority none = ReloadablePriority.none(clock);

        assertThat(none.state().source()).isEqualTo("aucune règle centrale");
        assertThat(none.state().rules().rules()).isEmpty();
        assertThat(none.state().error()).isNull();
        assertThat(none.of(List.of())).isEqualTo(5);
    }

    @Test
    void centralRulesApplyWithoutRestart() {
        ReloadablePriority priority = ReloadablePriority.none(clock);
        PrioritySource.Snapshot central = new PrioritySource.Snapshot(new PriorityRules(6, List.of(
                new PriorityRule("irm", 2, DicomCondition.of("Règle", Map.of("Modality", "MR"), null)))),
                "configuration centrale n° 3", clock.instant(), null);
        AtomicReference<Optional<PrioritySource.Snapshot>> current = new AtomicReference<>(Optional.of(central));
        priority.central(current::get);

        assertThat(priority.snapshot().source()).isEqualTo("configuration centrale n° 3");
        assertThat(priority.of(List.of())).isEqualTo(6);

        current.set(Optional.empty());
        assertThat(priority.state().source()).as("bloc de priorité retiré").isEqualTo("aucune règle centrale");
        assertThat(priority.of(List.of())).isEqualTo(5);
        assertThat(ReloadablePriority.fixed(central.rules(), clock).state().source()).isEqualTo("configuration");
    }
}
