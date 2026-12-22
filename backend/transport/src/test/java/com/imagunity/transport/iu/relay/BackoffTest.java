package com.imagunity.transport.iu.relay;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void theDelayDoublesUpToTheLimitAndStartsAgainAfterASuccess() {
        Backoff backoff = new Backoff(Duration.ofSeconds(5));
        assertThat(LongStream.range(0, 5).map(i -> backoff.next().toSeconds())).containsExactly(1L, 2L, 4L, 5L, 5L);
        backoff.reset();
        assertThat(backoff.next()).isEqualTo(Duration.ofSeconds(1));
    }
}
