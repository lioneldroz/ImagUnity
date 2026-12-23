package com.imagunity.dicom.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.dicom.TestDatasets;
import com.imagunity.dicom.input.AcceptedInstance;
import com.imagunity.dicom.input.DicomInputConfig;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.InputLimits;
import com.imagunity.dicom.input.RefusedInstanceException;
import com.imagunity.dicom.input.TestDisk;
import com.imagunity.dicom.input.TestInput;
import com.imagunity.dicom.input.TestListener;
import com.imagunity.dicom.input.TestPorts;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.rules.RoutingRule;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** STOW-RS : instances déposées par HTTP, même traitement que le C-STORE (contrôles, routage, étude). */
class StowServiceTest {

    private static final String TYPE = "multipart/related; type=\"application/dicom\"; boundary=" + "frontiere-42";

    @TempDir
    Path storage;

    private final BlockingQueue<ReceivedStudy> studies = new LinkedBlockingQueue<>();
    /** Entrée DICOM de la configuration centrale, simulée : destination fixe IU_TO_B, routage des IRM sur IU_AUTO. */
    private static final TestInput INPUT = TestInput.of(Set.of("ORTHANC_A"), Map.of("IU_TO_B", "box-b"))
            .routing("IU_AUTO", new RoutingRule("irm", Map.of("Modality", "MR"), List.of("box-b", "box-c")));

    private DicomStoreScp scp;
    private StowService stow;

    @BeforeEach
    void setUp() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        DicomInputConfig config = new DicomInputConfig("127.0.0.1", port, storage, Duration.ofMillis(400), 0);
        scp = new DicomStoreScp(config, TestListener.to(studies::add));
        scp.central(INPUT.supplier());
        TestPorts.start(scp);
        stow = new StowService(scp);
    }

    @AfterEach
    void tearDown() {
        scp.stop();
    }

    static byte[] part10(Attributes dataset) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DicomOutputStream out = new DicomOutputStream(bytes, UID.ExplicitVRLittleEndian)) {
            out.writeDataset(dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian), dataset);
        }
        return bytes.toByteArray();
    }

    private static Attributes image(String study, String sop, String modality) {
        Attributes attrs = TestDatasets.ct(study, study + ".1", sop);
        attrs.setString(Tag.Modality, VR.CS, modality);
        return attrs;
    }

    private StowService.Response post(String aet, String studyUid, List<byte[]> parts) throws IOException {
        return stow.store("dicomweb:pacs", aet, studyUid, TYPE, new ByteArrayInputStream(
                MultipartRelatedReaderTest.body("", parts, "application/dicom")));
    }

    @Test
    void instancesAreStoredAndTheStudyIsHandedOver() throws Exception {
        StowService.Response response = post("IU_TO_B", null, List.of(
                part10(image("2.25.80", "2.25.80.1.1", "CT")), part10(image("2.25.80", "2.25.80.1.2", "CT"))));

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.contentType()).isEqualTo("application/dicom+json");
        assertThat(response.body()).startsWith("{\"00081199\":{\"vr\":\"SQ\",\"Value\":[")
                .contains("\"00081155\":{\"vr\":\"UI\",\"Value\":[\"2.25.80.1.2\"]}")
                .contains("\"00081150\":{\"vr\":\"UI\",\"Value\":[\"" + UID.CTImageStorage + "\"]}")
                .doesNotContain("00081198");
        ReceivedStudy study = studies.poll(5, TimeUnit.SECONDS);
        assertThat(study).isNotNull();
        assertThat(study.destination()).isEqualTo("box-b");
        assertThat(study.callingAets()).containsExactly("dicomweb:pacs");
        assertThat(study.instances()).hasSize(2);
    }

    @Test
    void routingRulesApplyToStowToo() throws Exception {
        assertThat(post("IU_AUTO", null, List.of(part10(image("2.25.81", "2.25.81.1.1", "MR")))).status())
                .isEqualTo(200);

        List<ReceivedStudy> received = new ArrayList<>(List.of(studies.poll(5, TimeUnit.SECONDS),
                studies.poll(5, TimeUnit.SECONDS)));
        received.sort(Comparator.comparing(ReceivedStudy::destination));
        assertThat(received).extracting(ReceivedStudy::destination).containsExactly("box-b", "box-c");
    }

    @Test
    void depositsAreRefusedBeforeTheDicomInputStartsAndAfterItStops() throws Exception {
        scp.stop(); // entrée de setUp arrêtée : la box s'arrête, le serveur web répond encore
        byte[] instance = part10(image("2.25.85", "2.25.85.1.1", "CT"));

        StowService.Response stopped = post("IU_TO_B", null, List.of(instance));
        assertThat(stopped.status()).isEqualTo(503);
        assertThat(stopped.body()).contains("non démarrée").contains("réessayer");
        assertThatThrownBy(() -> scp.storePart10("p", "IU_TO_B",
                        new ByteArrayInputStream(instance), null))
                .isInstanceOfSatisfying(RefusedInstanceException.class,
                        e -> assertThat(e.getStatus()).as("à réessayer").isEqualTo(Status.OutOfResources));

        // Premier démarrage : dossier de réception pas encore créé, et l'entrée pas encore ouverte.
        DicomStoreScp fresh = new DicomStoreScp(new DicomInputConfig("127.0.0.1", freePort(),
                storage.resolve("neuf"), Duration.ofMillis(400), 0), TestListener.to(studies::add));
        fresh.central(INPUT.supplier());
        StowService early = new StowService(fresh);
        assertThat(early.store("dicomweb:pacs", "IU_TO_B", null, TYPE, new ByteArrayInputStream(
                MultipartRelatedReaderTest.body("", List.of(instance), "application/dicom"))).status())
                .as("pas « fichier illisible » : entrée pas prête").isEqualTo(503);
        assertThat(storage.resolve("neuf")).as("rien d'écrit").doesNotExist();

        TestPorts.start(fresh);
        try {
            assertThat(early.store("dicomweb:pacs", "IU_TO_B", null, TYPE, new ByteArrayInputStream(
                    MultipartRelatedReaderTest.body("", List.of(instance), "application/dicom"))).status())
                    .isEqualTo(200);
            assertThat(studies.poll(5, TimeUnit.SECONDS)).isNotNull();
        } finally {
            fresh.stop();
        }
    }

    @Test
    void stopWaitsForADepositInProgress() throws Exception {
        byte[] instance = part10(image("2.25.86", "2.25.86.1.1", "CT"));
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // Corps qui n'arrive qu'à moitié, puis attend : dépôt en cours au moment de l'arrêt.
        java.io.InputStream slow = new java.io.FilterInputStream(new ByteArrayInputStream(instance)) {
            private boolean paused;

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (!paused) {
                    paused = true;
                    reading.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new java.io.InterruptedIOException();
                    }
                }
                return super.read(b, off, len);
            }
        };
        CompletableFuture<AcceptedInstance> deposit =
                CompletableFuture.supplyAsync(() -> {
                    try {
                        return scp.storePart10("p", "IU_TO_B", slow, null);
                    } catch (RefusedInstanceException e) {
                        throw new IllegalStateException(e);
                    }
                });
        assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Void> stopping = CompletableFuture.runAsync(scp::stop);
        Thread.sleep(300);
        assertThat(stopping).as("l'arrêt attend le dépôt en cours").isNotDone();
        assertThatThrownBy(() -> scp.storePart10("p", "IU_TO_B",
                new ByteArrayInputStream(instance), null)).as("nouveau dépôt pendant l'arrêt").hasMessageContaining(
                "non démarrée");

        release.countDown();
        assertThat(deposit.get(5, TimeUnit.SECONDS).sopInstanceUid()).isEqualTo("2.25.86.1.1");
        stopping.get(5, TimeUnit.SECONDS);
        assertThat(storage.resolve("IU_TO_B/box-b/2.25.86/2.25.86.1"))
                .as("instance sur le disque, reprise au prochain démarrage").isNotEmptyDirectory();
    }

    @Test
    void anInstanceRoutedToTwoPartnersIsKeptForNoneIfACopyFails() throws Exception {
        // Le dossier de box-c ne peut pas être créé (un fichier porte son nom) : la seconde copie échoue.
        Files.createDirectories(storage.resolve("IU_AUTO"));
        Path blocker = Files.writeString(storage.resolve("IU_AUTO/box-c"), "pas un dossier");
        byte[] mri = part10(image("2.25.87", "2.25.87.1.1", "MR"));

        assertThatThrownBy(() -> scp.storePart10("p", "IU_AUTO",
                        new ByteArrayInputStream(mri), null))
                .isInstanceOfSatisfying(RefusedInstanceException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(Status.ProcessingFailure));
        assertThat(storage.resolve("IU_AUTO/box-b/2.25.87/2.25.87.1"))
                .as("copie de box-b retirée").isEmptyDirectory();
        assertThat(studies.poll(1, TimeUnit.SECONDS)).as("rien ne part, pas même vers box-b").isNull();

        // Le PACS renvoie l'instance une fois le problème réglé : elle part vers les deux.
        Files.delete(blocker);
        assertThat(scp.storePart10("p", "IU_AUTO", new ByteArrayInputStream(mri), null).destinations())
                .containsExactly("box-b", "box-c");
        List<ReceivedStudy> received = new ArrayList<>(List.of(studies.poll(5, TimeUnit.SECONDS),
                studies.poll(5, TimeUnit.SECONDS)));
        assertThat(received).extracting(ReceivedStudy::destination).containsExactlyInAnyOrder("box-b", "box-c");
    }

    @Test
    void anInstanceWhoseSopClassDiffersFromItsMetadataIsRefusedAtTheSource() throws Exception {
        Attributes dataset = image("2.25.88", "2.25.88.1.1", "CT");
        Attributes staleMeta = dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian);
        staleMeta.setString(Tag.MediaStorageSOPClassUID, VR.UI, UID.SecondaryCaptureImageStorage);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DicomOutputStream out = new DicomOutputStream(bytes, UID.ExplicitVRLittleEndian)) {
            out.writeDataset(staleMeta, dataset);
        }

        assertThatThrownBy(() -> scp.storePart10("p", "IU_TO_B",
                        new ByteArrayInputStream(bytes.toByteArray()), null))
                .isInstanceOfSatisfying(RefusedInstanceException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(Status.CannotUnderstand);
                    assertThat(e.getMessage()).contains("SOP Class UID");
                });
        assertThat(studies.poll(1, TimeUnit.SECONDS)).as("rien ne part").isNull();
    }

    @Test
    void aReceptionThatWouldFillTheDiskIsStoppedWhileWriting() throws Exception {
        DicomStoreScp tight = new DicomStoreScp(new DicomInputConfig("127.0.0.1", freePort(),
                storage.resolve("serre"), Duration.ofMillis(400), 1000), TestListener.to(studies::add));
        tight.central(INPUT.supplier());
        AtomicInteger probes = new AtomicInteger();
        // Assez d'espace au contrôle initial, plus assez pendant l'écriture (autres réceptions en parallèle).
        TestDisk.usable(tight, () -> probes.getAndIncrement() == 0 ? Long.MAX_VALUE : 0, 100);
        TestPorts.start(tight);
        try {
            assertThatThrownBy(() -> tight.storePart10("p", "IU_TO_B",
                            new ByteArrayInputStream(part10(image("2.25.89", "2.25.89.1.1", "CT"))), null))
                    .isInstanceOfSatisfying(RefusedInstanceException.class, e -> {
                        assertThat(e.getStatus()).as("à réessayer").isEqualTo(Status.OutOfResources);
                        assertThat(e.getMessage()).contains("Espace disque");
                    });
            assertThat(probes.get()).as("contrôlé aussi pendant l'écriture").isGreaterThan(1);
            try (var files = Files.walk(storage.resolve("serre"))) {
                assertThat(files.filter(Files::isRegularFile)).as("rien ne reste sur le disque").isEmpty();
            }
        } finally {
            tight.stop();
        }
    }

    @Test
    void partialFailuresAreReportedPerInstance() throws Exception {
        Attributes otherStudy = image("2.25.99", "2.25.99.1.1", "CT");
        byte[] notDicom = "pas un fichier DICOM".getBytes(StandardCharsets.UTF_8);
        byte[] noRule = part10(image("2.25.82", "2.25.82.1.1", "CT"));

        StowService.Response mixed = post("IU_TO_B", "2.25.82", List.of(
                part10(image("2.25.82", "2.25.82.1.2", "CT")), part10(otherStudy), notDicom));
        assertThat(mixed.status()).isEqualTo(202);
        assertThat(mixed.body()).startsWith("{\"00081198\"")
                .contains("\"00081155\":{\"vr\":\"UI\",\"Value\":[\"2.25.99.1.1\"]},\"00081197\":{\"vr\":\"US\",\"Value\":["
                        + 0xA900 + "]}")
                .contains("{\"00081197\":{\"vr\":\"US\",\"Value\":[" + Status.CannotUnderstand + "]}")
                .contains("\"00081199\"");

        StowService.Response refused = post("IU_AUTO", null, List.of(noRule));
        assertThat(refused.status()).as("aucune règle : rien d'accepté").isEqualTo(409);
        assertThat(refused.body()).contains("\"00081197\":{\"vr\":\"US\",\"Value\":[" + Status.ProcessingFailure + "]}")
                .doesNotContain("00081199");
        StowService.Response unknown = post("IU_INCONNU", null, List.of(noRule));
        assertThat(unknown.status()).as("adresse erronée : dit une fois, sans lire les instances").isEqualTo(404);
        assertThat(unknown.body()).contains("Destination DICOM inconnue : IU_INCONNU");
        assertThat(post("IU\nFAUX", null, List.of(noRule)).body()).as("nettoyée pour la réponse et le journal")
                .endsWith("IU?FAUX");
        try (var files = Files.walk(storage)) {
            assertThat(files.filter(p -> p.toString().endsWith(".part"))).as("aucun reste temporaire").isEmpty();
        }
    }

    @Test
    void aFullDiskAsksToRetryUnlessAnInstanceWasAccepted() throws Exception {
        byte[] first = part10(image("2.25.86", "2.25.86.1.1", "CT"));
        byte[] second = part10(image("2.25.86", "2.25.86.1.2", "CT"));
        TestDisk.usable(scp, () -> -1, Long.MAX_VALUE);

        StowService.Response full = post("IU_TO_B", null, List.of(first, "pas un fichier DICOM".getBytes(
                StandardCharsets.UTF_8)));

        assertThat(full.status()).as("à réessayer, pas un refus définitif").isEqualTo(503);
        assertThat(full.contentType()).isEqualTo("application/dicom+json");
        assertThat(full.body()).contains("\"00081197\":{\"vr\":\"US\",\"Value\":[" + Status.OutOfResources + "]}");

        AtomicInteger probes = new AtomicInteger();
        TestDisk.usable(scp, () -> probes.getAndIncrement() == 0 ? Long.MAX_VALUE : -1, Long.MAX_VALUE);
        assertThat(post("IU_TO_B", null, List.of(first, second)).status()).as("une partie acceptée").isEqualTo(202);
    }

    @Test
    void anInstanceCutShortIsReportedOnce() throws Exception {
        byte[] first = part10(image("2.25.87", "2.25.87.1.1", "CT"));
        byte[] second = part10(image("2.25.87", "2.25.87.1.2", "CT"));
        String end = "\r\n--frontiere-42--\r\népilogue ignoré";
        int endLength = end.getBytes(StandardCharsets.UTF_8).length;
        byte[] one = MultipartRelatedReaderTest.body("", List.of(first), "application/dicom");
        byte[] two = MultipartRelatedReaderTest.body("", List.of(first, second), "application/dicom");

        StowService.Response alone = post(Arrays.copyOf(one, one.length - endLength - 20));
        assertThat(alone.status()).isEqualTo(409);
        assertThat(failures(alone)).isEqualTo(1);

        StowService.Response last = post(Arrays.copyOf(two, two.length - endLength - 20));
        assertThat(last.status()).as("la première est acceptée").isEqualTo(202);
        assertThat(failures(last)).isEqualTo(1);

        // Coupée dans les en-têtes de la seconde : elle n'a pas encore été comptée.
        StowService.Response headers = post(Arrays.copyOf(two, one.length - endLength + 25));
        assertThat(headers.status()).isEqualTo(202);
        assertThat(failures(headers)).isEqualTo(1);
    }

    private StowService.Response post(byte[] body) throws IOException {
        return stow.store("dicomweb:pacs", "IU_TO_B", null, TYPE, new ByteArrayInputStream(body));
    }

    /** Nombre d'instances refusées dans la réponse : chacune porte une cause (Failure Reason). */
    private static int failures(StowService.Response response) {
        return response.body().split("\"00081197\"", -1).length - 1;
    }

    @Test
    void requestsThatAreNotStowAreRejected() throws IOException {
        byte[] ok = part10(image("2.25.83", "2.25.83.1.1", "CT"));
        assertThat(stow.store("p", "IU_TO_B", null, "application/dicom", new ByteArrayInputStream(ok)).status())
                .isEqualTo(415);
        assertThat(stow.store("p", "IU_TO_B", null, null, new ByteArrayInputStream(ok)).status()).isEqualTo(415);
        assertThat(stow.store("p", "IU_TO_B", null, "multipart/related; type=\"application/dicom+json\"; boundary=x",
                new ByteArrayInputStream(ok)).status()).isEqualTo(415);
        assertThat(stow.store("p", "IU_TO_B", null, "multipart/related; type=\"application/dicom\"",
                new ByteArrayInputStream(ok)).status()).isEqualTo(400);
        assertThat(stow.store("p", "IU_TO_B", null, "multipart/related; boundary=" + "x".repeat(250),
                new ByteArrayInputStream(ok)).status()).isEqualTo(400);
        assertThat(stow.store("p", "IU_TO_B", "pas-un-uid", TYPE, new ByteArrayInputStream(ok)).status())
                .isEqualTo(400);
        assertThat(stow.store("p", "IU_TO_B", null, TYPE, new ByteArrayInputStream("vide".getBytes())).status())
                .as("corps illisible").isEqualTo(400);
        assertThat(stow.store("p", "IU_TO_B", null, TYPE, new ByteArrayInputStream(
                ("--frontiere-42--").getBytes(StandardCharsets.UTF_8))).status()).as("aucune instance").isEqualTo(400);
        byte[] truncated = MultipartRelatedReaderTest.body("", List.of(ok), "application/dicom");
        truncated = Arrays.copyOf(truncated, truncated.length - 20);
        byte[] twoParts = new byte[0];
        StowService.Response cut = stow.store("p", "IU_TO_B", null, TYPE, new ByteArrayInputStream(
                concat(MultipartRelatedReaderTest.body("", List.of(ok), "application/dicom"), truncated, twoParts)));
        assertThat(cut.status()).isIn(200, 202);
        byte[] otherType = MultipartRelatedReaderTest.body("", List.of(ok), "text/plain");
        assertThat(stow.store("p", "IU_TO_B", null, TYPE, new ByteArrayInputStream(otherType)).body())
                .contains("00081198");
        // Métadonnées DICOM JSON : ce n'est pas une instance Part 10, refusée sans être écrite sur le disque.
        LongSupplier untouched = () -> {
            throw new AssertionError("partie de métadonnées traitée comme une instance");
        };
        TestDisk.usable(scp, untouched, Long.MAX_VALUE);
        byte[] metadata = MultipartRelatedReaderTest.body("", List.of(ok), "application/dicom+json");
        StowService.Response json = stow.store("p", "IU_TO_B", null, TYPE, new ByteArrayInputStream(metadata));
        assertThat(json.status()).isEqualTo(409);
        assertThat(json.body()).contains("{\"00081197\":{\"vr\":\"US\",\"Value\":[" + Status.CannotUnderstand + "]}");
        assertThat(stow.store("p", "IU_TO_B", null, "Multipart/Related ; type=\"application/dicom\"; boundary=x",
                new ByteArrayInputStream("--x--".getBytes(StandardCharsets.UTF_8))).status())
                .as("type reconnu quelle que soit la casse").isEqualTo(400);
    }

    @Test
    void part10IsRequiredWithValidMetadataAndFreeSpace() throws IOException {
        Attributes dataset = image("2.25.84", "2.25.84.1.1", "CT");
        ByteArrayOutputStream noMeta = new ByteArrayOutputStream();
        try (DicomOutputStream out = new DicomOutputStream(noMeta, UID.ExplicitVRLittleEndian)) {
            out.writeDataset(null, dataset);
        }
        Attributes badMeta = dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian);
        badMeta.setString(Tag.MediaStorageSOPInstanceUID, VR.UI, "pas-un-uid");
        ByteArrayOutputStream badUids = new ByteArrayOutputStream();
        try (DicomOutputStream out = new DicomOutputStream(badUids, UID.ExplicitVRLittleEndian)) {
            out.writeDataset(badMeta, dataset);
        }

        assertThatThrownBy(() -> scp.storePart10("p", "IU_TO_B",
                new ByteArrayInputStream(noMeta.toByteArray()), null)).hasMessageContaining("Part 10");
        assertThatThrownBy(() -> scp.storePart10("p", "IU_TO_B",
                new ByteArrayInputStream(badUids.toByteArray()), null)).hasMessageContaining("UID des méta");
        assertThatThrownBy(() -> scp.storePart10("p", null,
                new ByteArrayInputStream(part10(dataset)), null)).hasMessageContaining("Destination inconnue");

        DicomStoreScp full = new DicomStoreScp(new DicomInputConfig("127.0.0.1", freePort(),
                storage.resolve("plein"), Duration.ofSeconds(1), Long.MAX_VALUE), TestListener.to(s -> { }));
        full.central(INPUT.supplier());
        TestPorts.start(full);
        try {
            assertThatThrownBy(() -> full.storePart10("p", "IU_TO_B",
                    new ByteArrayInputStream(part10(dataset)), null))
                    .isInstanceOfSatisfying(RefusedInstanceException.class,
                            e -> assertThat(e.getStatus()).isEqualTo(Status.OutOfResources));
        } finally {
            full.stop();
        }

        DicomStoreScp small = new DicomStoreScp(new DicomInputConfig("127.0.0.1", freePort(),
                storage.resolve("petit"), Duration.ofSeconds(1), 0), TestListener.to(s -> { }));
        small.central(INPUT.supplier());
        small.limits(new InputLimits(100, 1, Duration.ofSeconds(1), Duration.ofSeconds(1), Set.of()));
        TestPorts.start(small);
        try {
            assertThatThrownBy(() -> small.storePart10("p", "IU_TO_B",
                    new ByteArrayInputStream(part10(dataset)), null)).hasMessageContaining("trop grande");
        } finally {
            small.stop();
        }
    }

    @Test
    void depositsWaitForTheCentralConfigurationOfTheInput() throws Exception {
        scp.central(Optional::empty);

        StowService.Response refused = post("IU_TO_B", null, List.of(part10(image("2.25.95", "2.25.95.1.1", "CT"))));

        assertThat(refused.status()).as("à réessayer").isEqualTo(503);
        assertThat(refused.body()).contains("configuration centrale");
        assertThat(studies.poll(1, TimeUnit.SECONDS)).isNull();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] a : arrays) {
            out.writeBytes(a);
        }
        return out.toByteArray();
    }
}
