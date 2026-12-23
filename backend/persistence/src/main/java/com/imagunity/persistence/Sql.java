package com.imagunity.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Ce que les dépôts SQL ont en commun : dates, et écriture forcée sur le disque. */
final class Sql {

    private Sql() {
    }

    /** Date telle que les colonnes {@code TIMESTAMP WITH TIME ZONE} l'attendent. */
    static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    /** H2 écrit en différé (500 ms par défaut), même une transaction validée. */
    static void sync(JdbcClient jdbc) {
        jdbc.sql("CHECKPOINT SYNC").update();
    }
}
