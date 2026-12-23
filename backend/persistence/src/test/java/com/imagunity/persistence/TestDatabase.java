package com.imagunity.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.store.fs.FileUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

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

    /**
     * Vérifie sur des copies de la base en service, comme les laisserait un arrêt brutal, que l'enregistrement n'y est
     * qu'une fois forcé. L'écriture différée est réglée très longue, pour que le test ne dépende pas du moment. Fichiers
     * en mémoire ({@code nioMemFS} de H2) : Windows interdit de copier le fichier d'une base ouverte.
     *
     * @param write enregistre une ligne dans la table, et rend de quoi la forcer sur le disque
     */
    static void writtenOnceForced(String table, Function<DataSource, Runnable> write) throws Exception {
        String base = "nioMemFS:base-" + UUID.randomUUID();
        try (Connection connection = DriverManager.getConnection("jdbc:h2:" + base + ";WRITE_DELAY=600000")) {
            DataSource live = new SingleConnectionDataSource(connection, true);
            Flyway.configure().dataSource(live).load().migrate();
            Sql.sync(JdbcClient.create(live));
            Runnable sync = write.apply(live);
            assertThat(countAfterStop(base, "-avant", table)).as("validé, mais pas encore écrit").isZero();

            sync.run();
            assertThat(countAfterStop(base, "-apres", table)).isEqualTo(1);
        }
    }

    /** Lignes de cette table dans une copie de la base en service : ce qu'en laisserait un arrêt brutal. */
    private static int countAfterStop(String base, String suffix, String table) throws Exception {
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
