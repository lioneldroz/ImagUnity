package com.imagunity.scenarios;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Vrai service d'annuaire du banc, base H2 en mémoire. */
final class DirectoryServer implements AutoCloseable {

    private final ConfigurableApplicationContext context;

    /** Démarre le service, base vide. */
    DirectoryServer(Path dir, Path organizationKey, String organizationCode, String publisherPassword) {
        Path conf = dir.resolve("conf/annuaire");
        Class<?> app = AppFiles.load("com.imagunity.directoryserver.DirectoryServerApplication");
        Path yml = AppFiles.copy(app, "application.yml", conf);
        Path migrations = AppFiles.copy(app, "db/migration", conf);
        context = new SpringApplicationBuilder(app).run(
                "--spring.config.location=file:" + yml,
                "--spring.flyway.locations=filesystem:" + migrations,
                "--spring.jmx.enabled=false",
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=jdbc:h2:mem:annuaire-" + UUID.randomUUID()
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--imagunity.directory.organization-key=" + organizationKey,
                "--imagunity.directory.organization-code=" + organizationCode,
                "--imagunity.directory.publisher-password=" + publisherPassword,
                "--imagunity.directory.generated-password-file=" + dir.resolve("annuaire-mot-de-passe.txt"));
    }

    /** Adresse du service. */
    URI url() {
        return URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
    }

    @Override
    public void close() {
        context.close();
    }
}
