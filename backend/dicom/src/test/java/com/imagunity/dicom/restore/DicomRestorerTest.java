package com.imagunity.dicom.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.imagunity.dicom.DicomEcho;
import com.imagunity.dicom.DicomScu;
import com.imagunity.dicom.HostileFiles;
import com.imagunity.dicom.TestDatasets;
import com.imagunity.dicom.input.DicomInputConfig;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.TestInput;
import com.imagunity.dicom.input.TestListener;
import com.imagunity.dicom.input.TestPorts;
import com.imagunity.domain.exam.PacsBusyException;
import com.imagunity.domain.exam.PacsUnavailableException;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.exam.StudyRestorer;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restitution vers un « PACS » de test : le SCP de la box elle-même, qui range ce qu'il reçoit.
 */
class DicomRestorerTest {

    private static final String STUDY = "2.25.5005";

    @TempDir
    Path dir;

    private int port;
    private DicomStoreScp pacs;
    private final BlockingQueue<ReceivedStudy> received = new LinkedBlockingQueue<>();
    private DicomRestorer restorer;

    @BeforeEach
    void setUp() throws IOException {
        port = freePort();
        pacs = pacs(0);
        restorer = restorerTo(new RestoreConfig("127.0.0.1", port, "ORTHANC_B", "IMAGUNITY_B"));
    }

    /** Restitution vers ce seul PACS : une route entrante centrale qui prend tout. */
    static DicomRestorer restorerTo(RestoreConfig target) {
        return restorerTo(target, DicomRestorer.DEFAULT_TIMEOUTS);
    }

    static DicomRestorer restorerTo(RestoreConfig target, DicomScu.Timeouts timeouts) {
        DicomRestorer restorer = new DicomRestorer(timeouts);
        Optional<DicomRestorer.Router> only = Optional.of((origin, dataset) -> List.of(target));
        restorer.router(() -> only);
        return restorer;
    }

    @Test
    void withoutAnIncomingRouteNothingIsRestored() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");

        assertThatThrownBy(() -> new DicomRestorer().restore(null, STUDY, List.of(instance)))
                .isInstanceOf(DicomValidationException.class).hasMessageContaining("Restitution non configurée");
        assertThat(received.poll(500, TimeUnit.MILLISECONDS)).isNull();
    }

    private DicomStoreScp pacs(long minFreeSpace) throws IOException {
        DicomStoreScp scp = new DicomStoreScp(new DicomInputConfig("127.0.0.1", port, dir.resolve("pacs"),
                Duration.ofMillis(300), minFreeSpace), TestListener.to(received::add));
        scp.central(TestInput.of(Set.of("IMAGUNITY_B"), Map.of("ORTHANC_B", "pacs")).supplier());
        TestPorts.start(scp);
        return scp;
    }

    @AfterEach
    void tearDown() {
        pacs.stop();
    }

    /** Fichier Part 10, comme ceux extraits d'un paquet. */
    private StudyRestorer.Instance instance(String series, String sop) throws IOException {
        Attributes ds = TestDatasets.ct(STUDY, series, sop);
        Path file = Files.createDirectories(dir.resolve("restore").resolve(series)).resolve(sop + ".dcm");
        try (DicomOutputStream out = new DicomOutputStream(file.toFile())) {
            out.writeDataset(ds.createFileMetaInformation(UID.ExplicitVRLittleEndian), ds);
        }
        return new StudyRestorer.Instance(series, sop, file);
    }

    @Test
    void restoresEveryInstanceUnchanged() throws Exception {
        List<StudyRestorer.Instance> instances = List.of(
                instance(STUDY + ".1", STUDY + ".1.1"), instance(STUDY + ".1", STUDY + ".1.2"),
                instance(STUDY + ".2", STUDY + ".2.1"));

        restorer.restore(null, STUDY, instances);

        ReceivedStudy study = received.poll(5, TimeUnit.SECONDS);
        assertThat(study).isNotNull();
        assertThat(study.studyInstanceUid()).isEqualTo(STUDY);
        assertThat(study.callingAets()).containsExactly("IMAGUNITY_B");
        assertThat(study.instances()).hasSize(3);
        for (ReceivedInstance arrived : study.instances()) {
            Path original = instances.stream().filter(i -> i.sopInstanceUid().equals(arrived.sopInstanceUid()))
                    .findFirst().orElseThrow().file();
            assertThat(dataset(arrived.file())).isEqualTo(dataset(original));
        }
    }

    @Test
    void refusesEverythingIfOneInstanceIsInvalid() throws Exception {
        List<StudyRestorer.Instance> instances = new ArrayList<>(List.of(instance(STUDY + ".1", STUDY + ".1.1")));
        StudyRestorer.Instance good = instance(STUDY + ".1", STUDY + ".1.2");
        instances.add(new StudyRestorer.Instance(good.seriesInstanceUid(), "2.25.999", good.file()));

        assertThatThrownBy(() -> restorer.restore(null, STUDY, instances))
                .isInstanceOf(DicomValidationException.class)
                .hasMessageContaining("SOP Instance UID différent du manifeste");
        assertThat(received.poll(1, TimeUnit.SECONDS)).as("rien n'est envoyé").isNull();
    }

    @Test
    void rejectsWrongStudyOrSeries() throws Exception {
        StudyRestorer.Instance ok = instance(STUDY + ".1", STUDY + ".1.1");

        assertThatThrownBy(() -> restorer.restore(null, "2.25.1", List.of(ok)))
                .hasMessageContaining("Study Instance UID");
        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance("2.25.1.9", ok.sopInstanceUid(), ok.file()))))
                .hasMessageContaining("Series Instance UID");
    }

    @Test
    void rejectsInconsistentFile() throws Exception {
        // Méta-informations et jeu de données qui ne désignent pas la même instance ou la même classe.
        Attributes ds = TestDatasets.ct(STUDY, STUDY + ".1", STUDY + ".1.1");
        Path otherSop = dir.resolve("autre-sop.dcm");
        try (DicomOutputStream out = new DicomOutputStream(otherSop.toFile())) {
            Attributes fmi = ds.createFileMetaInformation(UID.ExplicitVRLittleEndian);
            fmi.setString(Tag.MediaStorageSOPInstanceUID, org.dcm4che3.data.VR.UI, STUDY + ".1.9");
            out.writeDataset(fmi, ds);
        }
        Path otherClass = dir.resolve("autre-classe.dcm");
        try (DicomOutputStream out = new DicomOutputStream(otherClass.toFile())) {
            Attributes fmi = ds.createFileMetaInformation(UID.ExplicitVRLittleEndian);
            fmi.setString(Tag.MediaStorageSOPClassUID, org.dcm4che3.data.VR.UI, UID.MRImageStorage);
            out.writeDataset(fmi, ds);
        }

        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.9", otherSop))))
                .hasMessageContaining("incohérent dans le fichier");
        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.1", otherClass))))
                .hasMessageContaining("SOP Class UID incohérent");
    }

    @Test
    void rejectsMalformedFiles() throws Exception {
        Path garbage = Files.write(dir.resolve("garbage.dcm"), new byte[] {1, 2, 3, 4});
        Path truncated = dir.resolve("tronque.dcm");
        byte[] full = Files.readAllBytes(instance(STUDY + ".1", STUDY + ".1.1").file());
        Files.write(truncated, java.util.Arrays.copyOf(full, full.length - 100));
        Path noMeta = dir.resolve("sans-meta.dcm");
        try (DicomOutputStream out = new DicomOutputStream(Files.newOutputStream(noMeta), UID.ExplicitVRLittleEndian)) {
            out.writeDataset(null, TestDatasets.ct(STUDY, STUDY + ".1", STUDY + ".1.3"));
        }

        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.1", garbage))))
                .isInstanceOf(DicomValidationException.class);
        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.1", truncated))))
                .isInstanceOf(DicomValidationException.class)
                .hasMessageContaining("illisible");
        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.3", noMeta))))
                .isInstanceOf(DicomValidationException.class);
    }

    @Test
    void rejectsEmptyStudy() {
        assertThatThrownBy(() -> restorer.restore(null, STUDY, List.of())).isInstanceOf(DicomValidationException.class);
    }

    @Test
    void reportsPacsRefusal() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        DicomRestorer wrongAet = restorerTo(new RestoreConfig("127.0.0.1", port, "INCONNU", "IMAGUNITY_B"));

        assertThatThrownBy(() -> wrongAet.restore(null, STUDY, List.of(instance)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("association refusée");
    }

    @Test
    void reportsUnreachablePacs() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        DicomRestorer nobody = restorerTo(new RestoreConfig("127.0.0.1", freePort(), "ORTHANC_B", "IMAGUNITY_B"));

        assertThatThrownBy(() -> nobody.restore(null, STUDY, List.of(instance)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("injoignable");
    }

    @Test
    void aPacsThatStopsAnsweringDoesNotBlockTheRestore() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        // Accepte la connexion TCP puis ne répond jamais (PACS figé, connexion à moitié ouverte).
        try (ServerSocket silent = new ServerSocket(0)) {
            Thread accepting = Thread.ofVirtual().start(() -> {
                try {
                    silent.accept();
                } catch (IOException ignored) {
                    // fermé à la fin du test
                }
            });
            Duration shortWait = Duration.ofMillis(300);
            DicomRestorer frozen = restorerTo(new RestoreConfig("127.0.0.1", silent.getLocalPort(),
                    "ORTHANC_B", "IMAGUNITY_B"), new DicomScu.Timeouts(shortWait, shortWait, shortWait, shortWait));

            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                    assertThatThrownBy(() -> frozen.restore(null, STUDY, List.of(instance)))
                            .isInstanceOf(IOException.class).hasMessageContaining("injoignable"));
            accepting.interrupt();
        }
        assertThat(DicomRestorer.DEFAULT_TIMEOUTS.response()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void reportsInstancesRejectedByThePacs() throws Exception {
        pacs.stop();
        pacs = pacs(Long.MAX_VALUE); // « disque plein » : le PACS refuse chaque instance
        List<StudyRestorer.Instance> instances = List.of(instance(STUDY + ".1", STUDY + ".1.1"),
                instance(STUDY + ".1", STUDY + ".1.2"));

        assertThatThrownBy(() -> restorer.restore(null, STUDY, instances))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("2 instance(s) refusée(s)")
                .hasMessageContaining("instance " + STUDY + ".1.1 : statut A700")
                .as("commentaire d'erreur du PACS repris").hasMessageContaining("Espace disque insuffisant");
    }

    @Test
    void refusesMoreSopClassesThanOneAssociationCanCarry() throws Exception {
        List<StudyRestorer.Instance> instances = new ArrayList<>();
        for (int i = 1; i <= 128; i++) {
            String sop = STUDY + ".1." + i;
            Attributes ds = TestDatasets.ct(STUDY, STUDY + ".1", sop);
            ds.setString(Tag.SOPClassUID, org.dcm4che3.data.VR.UI, "1.2.826.0.1.3680043.10.99." + i);
            Path file = Files.createDirectories(dir.resolve("classes")).resolve(sop + ".dcm");
            try (DicomOutputStream out = new DicomOutputStream(file.toFile())) {
                out.writeDataset(ds.createFileMetaInformation(UID.ExplicitVRLittleEndian), ds);
            }
            instances.add(new StudyRestorer.Instance(STUDY + ".1", sop, file));
        }

        assertThatThrownBy(() -> restorer.restore(null, STUDY, instances))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Trop de combinaisons");
    }

    @Test
    void interruptionStopsTheRestore() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        // Interruption avant l'envoi : aucune association n'est ouverte, donc rien n'est transmis au PACS
        // (auparavant, une acceptation d'association arrivée assez vite laissait partir l'instance malgré tout,
        // et le PACS l'écrivait pendant la suppression du dossier temporaire).
        Thread.currentThread().interrupt();
        boolean stillInterrupted;
        try {
            assertThatThrownBy(() -> restorer.restore(null, STUDY, List.of(instance)))
                    .isInstanceOf(java.io.InterruptedIOException.class)
                    .hasMessageContaining("interrompue");
        } finally {
            stillInterrupted = Thread.interrupted();
        }
        assertThat(stillInterrupted).as("statut d'interruption conservé pour l'appelant").isTrue();
        try (var files = Files.walk(dir.resolve("pacs"))) {
            assertThat(files.filter(Files::isRegularFile)).as("rien n'est parvenu au PACS").isEmpty();
        }
    }

    @Test
    void interruptionWhileWaitingForThePacsStopsTheRestore() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        // PACS qui accepte la connexion TCP mais ne répond pas : la restitution attend l'acceptation de l'association.
        try (ServerSocket silent = new ServerSocket(0)) {
            DicomRestorer waiting = restorerTo(new RestoreConfig("127.0.0.1", silent.getLocalPort(),
                    "ORTHANC_B", "IMAGUNITY_B"));
            java.util.concurrent.atomic.AtomicReference<Throwable> outcome = new java.util.concurrent.atomic.AtomicReference<>();
            Thread restore = Thread.ofPlatform().start(() -> {
                try {
                    waiting.restore(null, STUDY, List.of(instance));
                } catch (Throwable e) {
                    outcome.set(e);
                }
            });
            try (java.net.Socket accepted = silent.accept()) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (restore.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertThat(restore.getState()).as("en attente de l'acceptation").isEqualTo(Thread.State.WAITING);
                restore.interrupt();
                assertThat(restore.join(Duration.ofSeconds(10))).as("restitution terminée").isTrue();
            }
            assertThat(outcome.get()).isInstanceOf(IOException.class).hasMessageContaining("interrompue");
        }
    }

    @Test
    void configValidation() {
        assertThatThrownBy(() -> new RestoreConfig(null, 104, "A", "B")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RestoreConfig("h", 0, "A", "B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoreConfig("h", 70000, "A", "B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoreConfig("h", 104, " ", "B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoreConfig("h", 104, "A", "X".repeat(17)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoreConfig("h", 104, null, "B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoreConfig("  ", 104, "A", "B")).hasMessageContaining("Adresse du PACS vide");
        assertThatThrownBy(() -> new RestoreConfig("h", 104, "PACS\\X", "B")).hasMessageContaining("PACS\\X");
        assertThatThrownBy(() -> new RestoreConfig("h", 104, "PACS\nX", "B")).as("caractère de contrôle")
                .hasMessageContaining("PACS?X");
        assertThat(new RestoreConfig(" pacs.local ", 104, " PACS.CHU ", "BOX B"))
                .as("espaces autour retirés ; point et espace intérieur admis dans l'AET d'un PACS")
                .isEqualTo(new RestoreConfig("pacs.local", 104, "PACS.CHU", "BOX B"));
        assertThatThrownBy(() -> new DicomRestorer((DicomScu.Timeouts) null)).isInstanceOf(NullPointerException.class);
    }

    private static Attributes dataset(Path file) throws IOException {
        try (DicomInputStream in = new DicomInputStream(file.toFile())) {
            in.readFileMetaInformation();
            return in.readDataset();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void aFileMeantToExhaustTheStackIsRefused() throws Exception {
        Attributes dataset = TestDatasets.ct(STUDY, STUDY + ".1", STUDY + ".1.9");
        dataset.remove(Tag.PixelData);
        Path file = HostileFiles.write(dir.resolve("imbrique.dcm"), dataset, UID.ExplicitVRLittleEndian,
                HostileFiles.nested(20_000));

        assertThatThrownBy(() -> restorer.restore(null, STUDY,
                List.of(new StudyRestorer.Instance(STUDY + ".1", STUDY + ".1.9", file))))
                .isInstanceOf(DicomValidationException.class);
    }

    // --- PACS arrêté, puis revenu ---

    private static PacsUnavailableException unavailable(DicomRestorer restorer, StudyRestorer.Instance instance) {
        return catchThrowableOfType(PacsUnavailableException.class,
                () -> restorer.restore(null, STUDY, List.of(instance)));
    }

    @Test
    void aStoppedPacsIsNotTriedAgainUntilItAnswers() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        pacs.stop();
        PacsUnavailableException stopped = unavailable(restorer, instance);
        assertThat(stopped).hasMessageContaining("injoignable");
        assertThat(restorer.reachable(stopped.pacs())).isFalse();

        pacs = pacs(0);
        assertThat(unavailable(restorer, instance)).as("pas de nouvel essai avant une minute")
                .hasMessageContaining("il y a moins d'une minute");
        assertThat(restorer.reachable(stopped.pacs())).isTrue();
        restorer.restore(null, STUDY, List.of(instance));

        assertThat(received.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(restorer.reachable(stopped.pacs())).isTrue();
    }

    @Test
    void theOtherPacsDoesNotReceiveTheStudyAtEachAttempt() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        RestoreConfig up = new RestoreConfig("127.0.0.1", port, "ORTHANC_B", "IMAGUNITY_B");
        RestoreConfig stopped = new RestoreConfig("127.0.0.1", freePort(), "ARRETE", "IMAGUNITY_B");
        Optional<DicomRestorer.Router> both = Optional.of((origin, dataset) -> List.of(up, stopped));
        restorer.router(() -> both);
        String name = unavailable(restorer, instance).pacs();
        assertThat(received.poll(5, TimeUnit.SECONDS)).as("premier essai").isNotNull();

        restorer.reachable(name);
        unavailable(restorer, instance);

        assertThat(received.poll(1, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void aPacsRemovedFromTheConfigurationIsNoLongerAwaited() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        pacs.stop();
        String name = unavailable(restorer, instance).pacs();

        restorer.router(Optional::empty);

        assertThat(restorer.reachable(name)).as("la restitution dira ce qui manque").isTrue();
    }

    @Test
    void aRefusalIsNotAStoppedPacs() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        DicomRestorer wrongAet = restorerTo(new RestoreConfig("127.0.0.1", port, "INCONNU", "IMAGUNITY_B"));

        assertThatThrownBy(() -> wrongAet.restore(null, STUDY, List.of(instance)))
                .isNotInstanceOf(PacsUnavailableException.class);
        assertThat(DicomEcho.answers("127.0.0.1", port, "INCONNU", "IMAGUNITY_B")).as("il répond").isTrue();
        assertThat(DicomEcho.unavailable(new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_TRANSIENT,
                AAssociateRJ.SOURCE_SERVICE_PROVIDER_PRES, AAssociateRJ.REASON_TEMPORARY_CONGESTION)))
                .as("PACS débordé").isTrue();
    }

    @Test
    void aPacsLostDuringTheTransmissionIsUnavailable() throws Exception {
        StudyRestorer.Instance instance = instance(STUDY + ".1", STUDY + ".1.1");
        // Entre la box et le PACS : laisse passer l'ouverture de l'association, puis coupe à la première image.
        try (ServerSocket relay = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> {
                try (Socket box = relay.accept(); Socket target = new Socket("127.0.0.1", port)) {
                    byte[] buffer = new byte[1 << 16];
                    target.getOutputStream().write(buffer, 0, box.getInputStream().read(buffer));
                    box.getOutputStream().write(buffer, 0, target.getInputStream().read(buffer));
                    box.getInputStream().read(buffer);
                } catch (IOException ignored) {
                    // fin du test
                }
            });
            DicomRestorer cut = restorerTo(new RestoreConfig("127.0.0.1", relay.getLocalPort(), "ORTHANC_B",
                    "IMAGUNITY_B"));

            assertThat(unavailable(cut, instance)).hasMessageContaining("ne répond plus");
        }
    }

    @Test
    void aPacsReceivesOneStudyAtATimeAndTheOthersAreFree() throws Exception {
        StudyRestorer.Instance slow = instance(STUDY + ".1", STUDY + ".1.1");
        StudyRestorer.Instance other = instance(STUDY + ".2", STUDY + ".2.1");
        StudyRestorer.Instance both = instance(STUDY + ".3", STUDY + ".3.1");
        RestoreConfig up = new RestoreConfig("127.0.0.1", port, "ORTHANC_B", "IMAGUNITY_B");
        try (ServerSocket silent = new ServerSocket(0)) { // la connexion s'ouvre, puis plus rien
            RestoreConfig frozen = new RestoreConfig("127.0.0.1", silent.getLocalPort(), "FIGE", "IMAGUNITY_B");
            Optional<DicomRestorer.Router> routes = Optional.of((origin, dataset) ->
                    switch (dataset.getString(Tag.SeriesInstanceUID)) {
                        case STUDY + ".1" -> List.of(frozen);
                        case STUDY + ".2" -> List.of(up);
                        default -> List.of(up, frozen);
                    });
            restorer.router(() -> routes);
            CompletableFuture<Void> restoring = CompletableFuture.runAsync(() -> assertThatThrownBy(() ->
                    restorer.restore(null, STUDY, List.of(slow))).isInstanceOf(PacsUnavailableException.class));
            Socket pending = silent.accept();

            PacsBusyException busy = catchThrowableOfType(PacsBusyException.class,
                    () -> restorer.restore(null, STUDY, List.of(slow)));
            assertThat(busy.pacs()).startsWith("FIGE@");
            assertThat(busy.free().toCompletableFuture()).isNotDone();
            assertThatThrownBy(() -> restorer.restore(null, STUDY, List.of(both)))
                    .isInstanceOf(PacsBusyException.class);
            assertThat(received.poll(500, TimeUnit.MILLISECONDS)).as("rien n'est envoyé à moitié").isNull();
            restorer.restore(null, STUDY, List.of(other));
            assertThat(received.poll(5, TimeUnit.SECONDS)).as("l'autre PACS reçoit").isNotNull();

            pending.close();
            restoring.get(10, TimeUnit.SECONDS);
            assertThat(busy.free().toCompletableFuture()).as("libéré, même en panne").isDone();
        }
        assertThat(unavailable(restorer, slow)).as("plus occupé").hasMessageContaining("il y a moins d'une minute");
    }
}
