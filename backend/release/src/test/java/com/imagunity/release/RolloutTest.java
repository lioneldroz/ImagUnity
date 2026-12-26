package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.TrustException;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Déploiement par vagues : part des box, pause. */
class RolloutTest {

    private static long taking(int percentage, long version) {
        Rollout rollout = new Rollout(version, percentage, false);
        return IntStream.range(0, 2000).filter(i -> rollout.waiting("box-" + i, version) == null).count();
    }

    @Test
    void aPartOfTheBoxesTakesTheVersion() {
        assertThat(taking(0, 31)).isZero();
        assertThat(taking(25, 31)).isBetween(400L, 600L);
        assertThat(taking(100, 31)).isEqualTo(2000);
    }

    @Test
    void wideningKeepsTheBoxesAlreadyConcernedAndEachVersionHasItsOwnOrder() {
        IntStream.range(0, 200).mapToObj(i -> "box-" + i).filter(b -> new Rollout(31L, 5, false).waiting(b, 31) == null)
                .forEach(b -> assertThat(new Rollout(31L, 25, false).waiting(b, 31)).isNull());
        assertThat(IntStream.range(0, 200).filter(i -> Rollout.rank("box-" + i, 31) != Rollout.rank("box-" + i, 32))
                .count()).isGreaterThan(150);
    }

    @Test
    void aPauseOrAnotherVersionMakesEveryBoxWait() {
        assertThat(new Rollout(31L, 100, true).waiting("box", 31)).contains("suspendu");
        assertThat(new Rollout(32L, 100, false).waiting("box", 31)).contains("pas encore décidé");
    }

    @Test
    void theFileIsReadStrictlyButAcceptsNewFields() {
        assertThat(Rollout.parse("{\"sequence\":31,\"percentage\":25,\"futur\":1}"))
                .isEqualTo(new Rollout(31L, 25, false));
        assertThatThrownBy(() -> Rollout.parse("{\"sequence\":31}")).isInstanceOf(TrustException.class);
        assertThatThrownBy(() -> new Rollout(31L, 101, false)).isInstanceOf(ReleaseException.class);
        assertThatThrownBy(() -> Rollout.parse("<html>")).isInstanceOf(TrustException.class);
    }
}
