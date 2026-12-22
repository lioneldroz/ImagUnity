package com.imagunity.directoryserver;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Dates en base : {@code TIMESTAMP WITH TIME ZONE}, écrites en UTC. */
final class Times {

    private Times() {
    }

    static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    /** @return {@code null} pour une date absente */
    static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }
}
