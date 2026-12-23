package com.imagunity.persistence;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.store.fs.FileUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Base H2 en mémoire, schéma créé par les vraies migrations Flyway. */
final class TestDatabase {

    private TestDatabase() {
    }

    static DataSource migrated() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        Flyway.configure().dataSource(dataSource).load().migrate();
        return dataSource;
    }

    /** Lignes de cette table dans une copie de la base en service : ce qu'en laisserait un arrêt brutal. */
    static int countAfterStop(String base, String suffix, String table) throws Exception {
        try (FileChannel in = FileUtils.open(base + ".mv.db", "r");
             FileChannel out = FileUtils.open(base + suffix + ".mv.db", "rw")) {
            ByteBuffer content = ByteBuffer.allocate(Math.toIntExact(in.size()));
            FileUtils.readFully(in, content);
            FileUtils.writeFully(out, content.flip());
        }
        try (Connection copy = DriverManager.getConnection("jdbc:h2:" + base + suffix);
             Statement statement = copy.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Plan d'exécution de cette requête : quels index elle emploie. */
    static String plan(DataSource database, String query) {
        return JdbcClient.create(database).sql("EXPLAIN " + query).query(String.class).single();
    }
}
