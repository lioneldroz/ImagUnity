package com.imagunity.scenarios;

import com.imagunity.transport.TransportPort;
import com.imagunity.transport.iu.LostChunksNow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Une vraie box ImagUnity, démarrée dans la JVM des tests avec sa propre configuration : base H2 et dossiers sur
 * disque (elle peut être arrêtée puis redémarrée sans rien perdre), entrée DICOM et console sur la boucle locale,
 * transport IU-T par le relais du banc, annuaire signé du banc.
 *
 * <p>Chaque box a son PACS simulé ({@link #pacs}) : celui de son établissement, qui lui envoie les examens (AET
 * {@link #pacsAet()}) et reçoit ceux qu'elle restitue.
 */
final class Box implements AutoCloseable {

    /**
     * Configuration d'une box. Ses routes partent dans sa configuration centrale ({@link Bench#connect}), qui
     * désigne les box destinataires par leur nom dans le banc.
     *
     * @param name        nom de la box (et AET de son PACS : {@code PACS_<NOM>})
     * @param routes      destinations DICOM : AET appelé → box destinataire
     * @param routingAet  destination DICOM routée par les champs DICOM ({@code null} : aucune)
     * @param rules       règles de routage par champ DICOM, sur {@code routingAet}
     * @param maxPartSize taille maximale d'un paquet (petite : examen découpé en plusieurs paquets)
     */
    record Spec(String name, Map<String, String> routes, String routingAet, List<Rule> rules, String maxPartSize) {

        static Spec of(String name) {
            return new Spec(name, Map.of(), null, List.of(), "900MB");
        }

        Spec route(String calledAet, String destination) {
            Map<String, String> all = new LinkedHashMap<>(routes);
            all.put(calledAet, destination);
            return new Spec(name, all, routingAet, rules, maxPartSize);
        }

        Spec routing(String aet, Rule... rules) {
            return new Spec(name, routes, aet, List.of(rules), maxPartSize);
        }

        Spec maxPartSize(String size) {
            return new Spec(name, routes, routingAet, rules, size);
        }
    }

    /** Règle de routage : champs DICOM qui doivent tous correspondre → box destinataires. */
    record Rule(String name, Map<String, String> and, List<String> to) {
    }

    private final Bench bench;
    final Spec spec;
    final Path dataDir;
    final int dicomPort = Ports.free();
    private final int httpPort = Ports.free();
    final FakePacs pacs;
    /** API de la console, avec le compte de l'opérateur. */
    final BoxConsole console;
    /** Dépôt DICOMweb. */
    final StowClient dicomWeb;
    private ConfigurableApplicationContext context;
    private UUID boxId;

    Box(Bench bench, Spec spec) {
        this.bench = bench;
        this.spec = spec;
        this.dataDir = bench.dir.resolve("box/" + spec.name());
        URI url = URI.create("http://127.0.0.1:" + httpPort);
        this.console = new BoxConsole(url);
        this.dicomWeb = new StowClient(url);
        this.pacs = new FakePacs(pacsAet()).start();
    }

    /** AET du PACS de l'établissement de cette box. */
    String pacsAet() {
        return "PACS_" + spec.name().toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /** AET de la box : appelé par son PACS, et sous lequel elle lui restitue les examens. */
    String aet() {
        return "IU_" + pacsAet().substring("PACS_".length());
    }

    /** Démarre la box (ou la redémarre après {@link #stop()}, avec son état). */
    void start() {
        if (context != null) {
            return;
        }
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Path conf = bench.dir.resolve("conf/box");
        Path yml = AppFiles.copy(AppFiles.load("com.imagunity.ImagUnityApplication"), "application.yml", conf);
        Path migrations = AppFiles.copy(AppFiles.load("com.imagunity.persistence.JdbcTransferRepository"),
                "db/migration", conf);
        List<String> args = new ArrayList<>(List.of(
                "--spring.config.location=file:" + yml,
                "--spring.flyway.locations=filesystem:" + migrations,
                "--spring.jmx.enabled=false",
                "--server.port=" + httpPort, "--server.address=127.0.0.1",
                "--spring.datasource.url=jdbc:h2:file:" + dataDir.resolve("imagunity"),
                "--imagunity.box.name=" + spec.name(),
                // Entrée DICOM (émetteurs, routes et PACS de restitution : configuration centrale, Bench#connect)
                "--imagunity.dicom.bind-address=127.0.0.1",
                "--imagunity.dicom.port=" + dicomPort,
                "--imagunity.dicom.storage-dir=" + dataDir.resolve("incoming"),
                "--imagunity.dicom.study-idle-timeout=1s",
                "--imagunity.dicom.min-free-space=1MB",
                "--imagunity.dicomweb.user=" + StowClient.USER,
                "--imagunity.dicomweb.password=" + StowClient.PASSWORD,
                // Envoi et restitution
                "--imagunity.orchestration.outbox-dir=" + dataDir.resolve("outbox"),
                "--imagunity.orchestration.max-part-size=" + spec.maxPartSize(),
                "--imagunity.restore.inbox-dir=" + dataDir.resolve("inbox"),
                // Console
                "--imagunity.console.user=" + BoxConsole.USER,
                "--imagunity.console.password=" + BoxConsole.PASSWORD,
                "--imagunity.console.generated-password-file=" + dataDir.resolve("mot-de-passe-console.txt"),
                // Annuaire et configuration centralisée
                "--imagunity.directory.url=" + bench.directory.url(),
                "--imagunity.directory.organization-key=" + bench.organizationKey,
                "--imagunity.directory.organization-code=" + bench.responsible.code(),
                "--imagunity.directory.identity-file=" + dataDir.resolve("identite-box.json"),
                "--imagunity.directory.identity-passphrase=phrase-de-passe-scenario-" + spec.name(),
                "--imagunity.directory.sync-interval=1s",
                "--imagunity.central-configuration.file=" + dataDir.resolve("configuration-centrale.json"),
                // Transport IU-T
                "--imagunity.transport.iu.relay=" + bench.relay.url(),
                "--imagunity.transport.iu.state-dir=" + dataDir.resolve("iu"),
                "--imagunity.transport.iu.chunk-size=256KB",
                "--spring.lifecycle.timeout-per-shutdown-phase=5s"));
        context = new SpringApplicationBuilder(BoxApplication.class).run(args.toArray(String[]::new));
        boxId = console.boxId();
    }

    /** Arrête la box (coupure de l'établissement) ; son état reste sur disque. */
    void stop() {
        if (context != null) {
            context.close();
            context = null;
        }
    }

    UUID boxId() {
        return boxId;
    }

    // --- Entrées DICOM ---

    /** Le PACS de l'établissement envoie l'étude en C-STORE à la destination {@code calledAet} de cette box. */
    List<Integer> cstore(String calledAet, Studies.Study study) throws Exception {
        return cstore(pacsAet(), calledAet, study);
    }

    /** Envoi en C-STORE depuis un émetteur d'AET {@code callingAet} (déclaré ou non). */
    List<Integer> cstore(String callingAet, String calledAet, Studies.Study study) throws Exception {
        try (PacsClient client = new PacsClient(callingAet, dicomPort)) {
            return client.store(calledAet, study.instances());
        }
    }

    @Override
    public void close() {
        stop();
        pacs.close();
    }

    /** Cherche tout de suite les morceaux perdus par le relais, sans attendre les cinq minutes habituelles. */
    void lookForLostChunks() {
        LostChunksNow.check(context.getBean(TransportPort.class));
    }

    /** Attend que les paquets annoncés soient entièrement sur le relais : l'annonce part avant la fin de leur envoi. */
    void awaitUploaded() {
        Waits.await(() -> LostChunksNow.idle(context.getBean(TransportPort.class)), "fin des envois de " + spec.name());
    }
}
