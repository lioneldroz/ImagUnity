package com.imagunity.domain.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalTime;
import org.junit.jupiter.api.Test;

class HistoryPolicyTest {

    @Test
    void aYearByDefaultAndNeverLessThanADay() {
        assertThat(HistoryPolicy.DEFAULT).isEqualTo(new HistoryPolicy(365, LocalTime.of(3, 0)));
        assertThatThrownBy(() -> new HistoryPolicy(0, LocalTime.NOON)).hasMessageContaining("au moins un jour");
    }
}
