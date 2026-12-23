package com.imagunity.dicom.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.dicom.LogText;
import com.imagunity.dicom.TestDatasets;
import com.imagunity.dicom.TestScu;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests de bout en bout : un vrai client DICOM pousse vers le SCP de la box. */
class DicomStoreScpTest {

    private static final String STUDY = "2.25.1001";
    private static final String SERIES_1 = "2.25.1001.1";
    private static final String SERIES_2 = "2.25.1001.2";

    @TempDir
    Path storage;

    private int port;
    /** Entrée DICOM de la configuration centrale, ici simulée : ORTHANC_A envoie à IU_TO_B, pour box-b. */
    private static final TestInput INPUT = TestInput.of(Set.of("ORTHANC_A"), Map.of("IU_TO_B", "box-b"));

    private DicomInputConfig config;
    private final BlockingQueue<ReceivedStudy> studies = new LinkedBlockingQueue<>();
    private DicomStoreScp scp;
    private TestScu pacs;

    @BeforeEach
    void setUp() throws IOException {
        port = freePort();
        config = new DicomInputConfig("127.0.0.1", port, storage, Duration.ofMillis(400), 0);
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);
        pacs = new TestScu("ORTHANC_A", port);
    }

    @AfterEach
    void tearDown() {
        pacs.close();
        scp.stop();
    }

    @Test
    void answersEcho() throws Exception {
        assertThat(pacs.echo("IU_TO_B")).isEqualTo(Status.Success);
    }

    @Test
    void receivesStudyAndSignalsItWhenComplete() throws Exception {
        List<Attributes> instances = List.of(
                TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"),
                TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.2"),
                TestDatasets.ct(STUDY, SERIES_2, "2.25.1001.2.1"));

        assertThat(pacs.store("IU_TO_B", instances)).containsOnly(Status.Success);

        ReceivedStudy study = studies.poll(5, TimeUnit.SECONDS);
        assertThat(study).isNotNull();
        assertThat(study.studyInstanceUid()).isEqualTo(STUDY);
        assertThat(study.calledAet()).isEqualTo("IU_TO_B");
        assertThat(study.destination()).isEqualTo("box-b");
        assertThat(study.callingAets()).containsExactly("ORTHANC_A");
        assertThat(study.instances()).hasSize(3);
        assertThat(study.seriesCount()).isEqualTo(2);

        // Les fichiers sont des DICOM Part 10 complets, identifiants conservés.
        for (ReceivedInstance instance : study.instances()) {
            assertThat(instance.file()).exists().startsWith(storage.resolve("IU_TO_B").resolve("box-b").resolve(STUDY));
            try (DicomInputStream in = new DicomInputStream(instance.file().toFile())) {
                Attributes fmi = in.readFileMetaInformation();
                Attributes ds = in.readDataset();
                assertThat(fmi.getString(Tag.MediaStorageSOPInstanceUID)).isEqualTo(instance.sopInstanceUid());
                assertThat(ds.getString(Tag.SOPInstanceUID)).isEqualTo(instance.sopInstanceUid());
                assertThat(ds.getString(Tag.StudyInstanceUID)).isEqualTo(STUDY);
                assertThat(ds.getBytes(Tag.PixelData)).hasSize(16 * 16 * 2);
            }
        }
        assertThat(studies.poll(1, TimeUnit.SECONDS)).as("une seule notification").isNull();
    }

    @Test
    void rejectsUnknownCallingAet() {
        try (TestScu intruder = new TestScu("INCONNU", port)) {
            assertThatThrownBy(() -> intruder.echo("IU_TO_B"))
                    .isInstanceOf(AAssociateRJ.class)
                    .satisfies(e -> assertThat(((AAssociateRJ) e).getReason())
                            .isEqualTo(AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED));
        }
    }

    @Test
    void rejectsUnknownDestination() {
        assertThatThrownBy(() -> pacs.echo("IU_TO_Z"))
                .isInstanceOf(AAssociateRJ.class)
                .satisfies(e -> assertThat(((AAssociateRJ) e).getReason())
                        .isEqualTo(AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED));
    }

    @Test
    void refusesEverythingUntilTheCentralConfigurationDescribesTheInput() throws Exception {
        scp.central(java.util.Optional::empty);

        assertThat(scp.configured()).isFalse();
        assertThat(scp.knowsDestination("IU_TO_B")).isFalse();
        assertThatThrownBy(() -> pacs.echo("IU_TO_B"))
                .as("refus temporaire : le PACS réessaiera").isInstanceOf(AAssociateRJ.class)
                .satisfies(e -> assertThat(((AAssociateRJ) e).getResult())
                        .isEqualTo(AAssociateRJ.RESULT_REJECTED_TRANSIENT));

        scp.central(INPUT.supplier());
        assertThat(pacs.echo("IU_TO_B")).as("configuration arrivée, sans redémarrage").isEqualTo(Status.Success);
    }

    @Test
    void rejectsInstanceWhoseUidDoesNotMatchTheCommand() throws Exception {
        int status = pacs.storeWithCommandUid("IU_TO_B", TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"),
                "2.25.9999");

        assertThat(status).isEqualTo(Status.CannotUnderstand);
        assertThat(studies.poll(1, TimeUnit.SECONDS)).isNull();
        assertThat(Files.list(storage.resolve(".tmp"))).isEmpty();
    }

    @Test
    void refusesAnInstanceWithoutPartner() throws Exception {
        // Configuration centralisée qui accepte l'émetteur et la destination mais ne désigne aucun partenaire.
        scp.central(() -> java.util.Optional.of(new CentralInput() {
            @Override
            public boolean callingAllowed(String callingAet, java.net.InetAddress from) {
                return true;
            }

            @Override
            public boolean calledKnown(String calledAet) {
                return true;
            }

            @Override
            public List<String> destinations(String source, String calledAet, Attributes dataset) {
                return List.of();
            }
        }));

        assertThat(pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"))))
                .containsExactly(Status.ProcessingFailure);
        assertThat(studies.poll(1, TimeUnit.SECONDS)).isNull();
        assertThat(Files.list(storage.resolve(".tmp"))).as("fichier temporaire retiré").isEmpty();
    }

    @Test
    void rejectsForgedStudyUid() throws Exception {
        List<Integer> statuses = pacs.store("IU_TO_B",
                List.of(TestDatasets.ct("../../evil", SERIES_1, "2.25.1001.1.1")));

        assertThat(statuses).containsExactly(Status.CannotUnderstand);
        assertThat(storage.resolve("IU_TO_B")).doesNotExist();
    }

    @Test
    void refusesInstancesWhenDiskSpaceIsLow() throws Exception {
        scp.stop();
        var tightConfig = new DicomInputConfig("127.0.0.1", port, storage, Duration.ofMillis(400), Long.MAX_VALUE);
        scp = new DicomStoreScp(tightConfig, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);

        List<Integer> statuses = pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));

        assertThat(statuses).containsExactly(Status.OutOfResources);
    }

    @Test
    void enforcesSourceAddressesAndInstanceSize() throws Exception {
        scp.stop();
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        scp.limits(new InputLimits(300, 4, Duration.ofSeconds(30), Duration.ofSeconds(5),
                Set.of("127.0.0.0/8")));
        TestPorts.start(scp);
        assertThat(pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"))))
                .as("instance de plus de 300 octets").containsExactly(Status.ProcessingFailure);
        assertThat(Files.list(storage.resolve(".tmp"))).isEmpty();

        scp.stop();
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        scp.limits(new InputLimits(1L << 30, 4, Duration.ofSeconds(30), Duration.ofSeconds(5),
                Set.of("10.20.0.0/16", "fd00::/8")));
        TestPorts.start(scp);
        assertThatThrownBy(() -> pacs.echo("IU_TO_B")).as("adresse hors des sources admises")
                .isInstanceOf(AAssociateRJ.class);
    }

    @Test
    void limitsAndSourcesAreChecked() throws Exception {
        assertThatThrownBy(() -> new InputLimits(0, 1, Duration.ofSeconds(1), Duration.ofSeconds(1), null))
                .isInstanceOf(IllegalArgumentException.class);
        for (String bad : List.of("pacs.local", "10.0.0.0/33", "10.0.0.0/x", "::1/129", "300.1.1.1", "abc:def")) {
            assertThatThrownBy(() -> SourceFilter.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        // Noms faits de lettres hexadécimales : refusés sans recherche DNS (plusieurs secondes sinon).
        for (String name : List.of("cafe", "beef", "bad", "dead/16")) {
            long start = System.nanoTime();
            assertThatThrownBy(() -> SourceFilter.parse(name)).as(name).hasMessageContaining("quatre nombres");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("sans DNS : " + name)
                    .isLessThan(Duration.ofMillis(500));
        }
        // Formes abrégées : « 192.168.1/24 » admettrait 192.168.0.0/24 sans le dire.
        for (String shortened : List.of("1", "10.1", "192.168.1", "192.168.1/24")) {
            assertThatThrownBy(() -> SourceFilter.parse(shortened)).as(shortened)
                    .hasMessageContaining("quatre nombres");
        }
        java.net.InetAddress inside = java.net.InetAddress.getByName("192.168.10.77");
        assertThat(SourceFilter.ANY.allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of()).allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of("192.168.10.0/24")).allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of("192.168.10.64/26")).allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of("192.168.10.0/26")).allows(inside)).isFalse();
        assertThat(SourceFilter.of(Set.of("192.168.10.77")).allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of(" 192.168.010.77 ")).allows(inside)).as("zéro en tête, espaces").isTrue();
        assertThat(SourceFilter.of(Set.of("192.168.11.0/24")).allows(inside)).isFalse();
        assertThat(SourceFilter.of(Set.of("fd00::/8")).allows(inside)).as("autre famille").isFalse();
        assertThat(SourceFilter.of(Set.of("0.0.0.0/0")).allows(inside)).isTrue();
        assertThat(SourceFilter.of(Set.of("::ffff:192.168.10.77")).allows(inside)).as("IPv4 écrite en IPv6").isTrue();
        assertThat(SourceFilter.of(Set.of("fd00::/8")).allows(java.net.InetAddress.getByName("fd00::5"))).isTrue();
        assertThatThrownBy(() -> new InputLimits(1, 1, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Set.of("192.168.1/24"))).as("refusé dès la configuration").isInstanceOf(IllegalArgumentException.class);
        assertThat(LogText.printable("PACS\nfaux journal\u0007")).isEqualTo("PACS?faux journal?");
        assertThat(LogText.printable("A".repeat(80))).hasSize(65);
        assertThat(LogText.printable(null)).isNull();
    }

    @Test
    void resumesPendingStudyAfterRestart() throws Exception {
        pacs.store("IU_TO_B", List.of(
                TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"),
                TestDatasets.ct(STUDY, SERIES_2, "2.25.1001.2.1")));
        scp.stop(); // arrêt avant la fin du délai d'inactivité
        assertThat(studies).isEmpty();

        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);

        ReceivedStudy study = studies.poll(5, TimeUnit.SECONDS);
        assertThat(study).isNotNull();
        assertThat(study.instances()).hasSize(2);
        assertThat(study.callingAets()).as("inconnu après reprise").isEmpty();
        assertThat(study.instances()).allSatisfy(i -> {
            assertThat(i.sopClassUid()).isEqualTo(org.dcm4che3.data.UID.CTImageStorage);
            assertThat(i.size()).isPositive();
        });
    }

    @Test
    void rejectsInvalidCommandUid() throws Exception {
        int status = pacs.storeWithCommandUid("IU_TO_B", TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"), "abc");

        assertThat(status).isEqualTo(Status.CannotUnderstand);
    }

    @Test
    void rejectsForgedSeriesUid() throws Exception {
        List<Integer> statuses = pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, "1..2", "2.25.1001.1.1")));

        assertThat(statuses).containsExactly(Status.CannotUnderstand);
    }

    @Test
    void reportsStudiesInProgress() throws Exception {
        scp.stop();
        var slowConfig = new DicomInputConfig("127.0.0.1", port, storage, Duration.ofMinutes(5), 0);
        scp = new DicomStoreScp(slowConfig, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);

        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));

        assertThat(scp.pendingStudies()).isEqualTo(1);
        assertThat(scp.studyIdleTimeout()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void sameScpRestartsAfterStop() throws Exception {
        scp.stop();

        TestPorts.start(scp);

        assertThat(pacs.echo("IU_TO_B")).isEqualTo(Status.Success);
    }

    @Test
    void failedStartCanBeRetried() throws Exception {
        try (java.net.ServerSocket taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            var busy = new DicomStoreScp(new DicomInputConfig("127.0.0.1", taken.getLocalPort(),
                    storage.resolve("busy"), Duration.ofMillis(400), 0), TestListener.to(studies::add));

            org.assertj.core.api.Assertions.assertThatThrownBy(busy::start).isInstanceOf(IOException.class);
            busy.stop(); // déjà libéré par l'échec : sans effet
        }
    }

    @Test
    void startAndStopAreIdempotent() throws Exception {
        TestPorts.start(scp);
        assertThat(pacs.echo("IU_TO_B")).isEqualTo(Status.Success);

        scp.close();
        scp.stop();
    }

    @Test
    void listensOnAllInterfacesWithoutBindAddress() throws Exception {
        scp.stop();
        var anyConfig = new DicomInputConfig(" ", port, storage, Duration.ofMillis(400), 0);
        scp = new DicomStoreScp(anyConfig, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);

        assertThat(pacs.echo("IU_TO_B")).isEqualTo(Status.Success);
    }

    @Test
    void ignoresPendingInstancesOfRemovedDestination() throws Exception {
        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));
        scp.stop();
        assertThat(studies).isEmpty();

        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(TestInput.of(Set.of("ORTHANC_A"), Map.of("IU_TO_C", "box-c")).supplier());
        TestPorts.start(scp);

        assertThat(studies.poll(1, TimeUnit.SECONDS)).isNull();
        assertThat(storage.resolve("IU_TO_B").resolve("box-b").resolve(STUDY)).as("fichiers conservés").exists();
    }

    /**
     * SCP dont le signalement d'étude reste bloqué (sans réagir à l'interruption) jusqu'à {@code release} : il
     * simule un traitement en cours au moment de l'arrêt.
     */
    private DicomStoreScp scpWithBlockedListener(CountDownLatch entered, CountDownLatch release, AtomicBoolean done)
            throws IOException {
        scp.stop();
        scp = new DicomStoreScp(config, TestListener.to(study -> {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        break;
                    }
                } catch (InterruptedException e) {
                    interrupted = true; // ignorée : traitement qui ne s'interrompt pas
                }
            }
            done.set(true);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);
        return scp;
    }

    @Test
    void stopWaitsForWorkInProgress() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        DicomStoreScp blocked = scpWithBlockedListener(entered, release, done);
        assertThat(pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1"))))
                .containsOnly(Status.Success);
        assertThat(entered.await(5, TimeUnit.SECONDS)).as("signalement en cours").isTrue();

        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                // fin du test
            }
            release.countDown();
        });
        blocked.stop();

        assertThat(done).as("stop() rend la main une fois le traitement terminé").isTrue();
    }

    @Test
    void stopGivesUpAfterTheTimeout() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        DicomStoreScp blocked = scpWithBlockedListener(entered, release, done);
        blocked.stopTimeout(Duration.ofMillis(100));
        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            long start = System.nanoTime();
            blocked.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThat(done).as("traitement toujours en cours").isFalse();
        } finally {
            release.countDown();
        }
    }

    @Test
    void interruptedStopDoesNotWait() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        DicomStoreScp blocked = scpWithBlockedListener(entered, release, done);
        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        boolean stillInterrupted;
        boolean finished;
        try {
            Thread.currentThread().interrupt();
            blocked.stop();
        } finally {
            stillInterrupted = Thread.interrupted();
            finished = done.get();
            release.countDown();
        }
        assertThat(stillInterrupted).as("statut d'interruption conservé").isTrue();
        assertThat(finished).as("stop() n'a pas attendu le traitement").isFalse();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void pendingInstancesAreResumedOnceTheCentralConfigurationArrives() throws Exception {
        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));
        scp.stop();
        assertThat(studies).isEmpty();

        // Redémarrage sans configuration centrale valide (horloge en retard, par exemple).
        AtomicReference<Optional<CentralInput>> central = new AtomicReference<>(Optional.empty());
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(central::get);
        TestPorts.start(scp);
        assertThat(studies.poll(1, TimeUnit.SECONDS)).as("rien sans configuration").isNull();

        central.set(Optional.of(INPUT));

        ReceivedStudy study = studies.poll(5, TimeUnit.SECONDS);
        assertThat(study).as("reprise sans redémarrage").isNotNull();
        assertThat(study.destination()).isEqualTo("box-b");
        assertThat(study.instances()).hasSize(1);
        assertThat(studies.poll(1, TimeUnit.SECONDS)).as("reprise une seule fois").isNull();
    }

    @Test
    void aFailingConfigurationDoesNotStopTheReportingOfStudies() throws Exception {
        pacs.store("IU_TO_B", List.of(TestDatasets.ct(STUDY, SERIES_1, "2.25.1001.1.1")));
        scp.stop();
        AtomicReference<Optional<CentralInput>> central = new AtomicReference<>(Optional.empty());
        AtomicBoolean failing = new AtomicBoolean();
        CountDownLatch failed = new CountDownLatch(1);
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(() -> {
            if (failing.get()) {
                failed.countDown();
                throw new IllegalStateException("panne simulée");
            }
            return central.get();
        });
        TestPorts.start(scp);

        failing.set(true);
        assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
        central.set(Optional.of(INPUT));
        failing.set(false);

        assertThat(studies.poll(5, TimeUnit.SECONDS)).as("tâche périodique toujours active").isNotNull();
    }
}
