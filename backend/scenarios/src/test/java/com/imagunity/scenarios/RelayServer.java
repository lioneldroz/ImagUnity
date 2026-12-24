package com.imagunity.scenarios;

import com.imagunity.directory.LocalDirectory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Vrai relais IU-T du banc : base H2 en mémoire, morceaux sur disque. Arrêté puis redémarré, il garde son état. */
final class RelayServer implements AutoCloseable {

    private final Path dir;
    private final Path organizationKey;
    private final String organizationCode;
    private final URI directoryUrl;
    private final Path storage;
    private final String database = "relais-" + UUID.randomUUID();
    private final int port = Ports.free();
    private ConfigurableApplicationContext context;

    RelayServer(Path dir, Path organizationKey, String organizationCode, URI directoryUrl) {
        this.dir = dir;
        this.organizationKey = organizationKey;
        this.organizationCode = organizationCode;
        this.directoryUrl = directoryUrl;
        try {
            this.storage = Files.createDirectories(dir.resolve("relais/morceaux"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Adresse du relais, la même après un redémarrage. */
    URI url() {
        return URI.create("http://127.0.0.1:" + port);
    }

    /** Démarre le relais (ou le redémarre après {@link #stop()}), avec son état : base et morceaux. */
    void start() {
        if (context != null) {
            return;
        }
        Path conf = dir.resolve("conf/relais");
        Class<?> app = AppFiles.load("com.imagunity.relay.RelayApplication");
        Path yml = AppFiles.copy(app, "application.yml", conf);
        Path migrations = AppFiles.copy(app, "db/migration", conf);
        context = new SpringApplicationBuilder(app, RelaySecurity.class).run(
                "--spring.config.location=file:" + yml,
                "--spring.flyway.locations=filesystem:" + migrations,
                "--spring.jmx.enabled=false",
                "--server.port=" + port, "--server.address=127.0.0.1",
                // Base en mémoire gardée tant que la JVM vit : un relais redémarré retrouve ses files et morceaux.
                "--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--imagunity.relay.instance-id=relais-scenario",
                "--imagunity.relay.storage-dir=" + storage,
                "--imagunity.relay.min-free-space=1MB",
                "--imagunity.relay.max-wait=2s",
                "--imagunity.relay.max-queues-per-box=20",
                "--imagunity.relay.directory.url=" + directoryUrl,
                "--imagunity.relay.directory.organization-key=" + organizationKey,
                "--imagunity.relay.directory.organization-code=" + organizationCode,
                "--imagunity.relay.directory.sync-interval=1s",
                "--spring.lifecycle.timeout-per-shutdown-phase=2s");
    }

    /** Arrête le relais (panne) : les box ne peuvent plus déposer ni relever. */
    void stop() {
        if (context != null) {
            context.close();
            context = null;
        }
    }

    /** Attend que le relais lise cet état de la box dans l'annuaire : il admet ou refuse ses requêtes d'après lui. */
    void awaitView(Box box, String status) {
        LocalDirectory view = context.getBean(LocalDirectory.class);
        Waits.await(() -> status.equals(view.status(box.boxId()).name()),
                "le relais voit " + box.spec.name() + " " + status);
    }

    @Override
    public void close() {
        stop();
    }

    /** Perd le contenu de tous les morceaux, pas sa base : disque remplacé, ou site central restauré. */
    int loseChunks() throws IOException {
        try (Stream<Path> files = Files.walk(storage)) {
            List<Path> chunks = files.filter(Files::isRegularFile).toList();
            for (Path chunk : chunks) {
                Files.delete(chunk);
            }
            return chunks.size();
        }
    }
}
