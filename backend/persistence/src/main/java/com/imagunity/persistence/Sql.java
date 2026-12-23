package com.imagunity.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Ce que les dépôts SQL ont en commun : dates, comptage par état, et écriture forcée sur le disque. */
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

    /** Nombre de lignes de cette table par état (états sans ligne absents). */
    static <S extends Enum<S>> Map<S, Long> countByState(JdbcClient jdbc, String table, Class<S> states) {
        Map<S, Long> counts = new EnumMap<>(states);
        jdbc.sql("SELECT state, COUNT(*) AS n FROM " + table + " GROUP BY state").query(rs -> {
            counts.put(Enum.valueOf(states, rs.getString("state")), rs.getLong("n"));
        });
        return counts;
    }
}
