package com.imagunity.dicom.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.dicom.HostileFiles;
import com.imagunity.dicom.SopIds;
import com.imagunity.dicom.TestDatasets;
import com.imagunity.rules.RoutingRule;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Traitement d'une instance reçue, sans réseau : contrôles, routage, rangement et rattachement. */
class InstanceIntakeTest {

    private static final String STUDY = "2.25.7001";
    private static final String SERIES = "2.25.7001.1";
    private static final String SOP = "2.25.7001.1.1";

    @TempDir
    Path storage;

    /** Entrée DICOM de la configuration centrale, simulée : IU_TO_B pour box-b, scanners sur IU_AUTO pour box-c. */
    private static final TestInput INPUT = TestInput.of(Set.of(), Map.of("IU_TO_B", "box-b"))
            .routing("IU_AUTO", new RoutingRule("ct", Map.of("Modality", "CT"), List.of("box-c")));

    private IncomingStore store;
    private StudyAssembler assembler;
    private InstanceIntake intake;

    @BeforeEach
    void setUp() throws IOException {
        store = new IncomingStore(storage);
        store.initialize();
        assembler = new StudyAssembler(Clock.systemUTC(), Duration.ofMinutes(1), TestListener.to(study -> { }));
        intake = new InstanceIntake(store, assembler);
    }

    /** Instance écrite dans un fichier temporaire, comme à la fin d'une réception. */
    private Path received(Attributes dataset) throws IOException {
        Path temp = store.newTempFile();
        try (DicomOutputStream out = new DicomOutputStream(temp.toFile())) {
            out.writeDataset(dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian), dataset);
        }
        return temp;
    }

    /** Fichiers rangés pour ce partenaire. */
    private List<Path> stored(String calledAet, String destination) throws IOException {
        Path series = storage.resolve(calledAet).resolve(destination).resolve(STUDY).resolve(SERIES);
        if (!Files.exists(series)) {
            return List.of();
        }
        try (var files = Files.list(series)) {
            return files.sorted().toList();
        }
    }

    private AcceptedInstance accept(CentralInput central, String calledAet, Path temp,
                                          String expectedStudy) throws DicomServiceException {
        return intake.accept(new Deposit(central, "ORTHANC_A", calledAet, expectedStudy), temp,
                new SopIds(UID.CTImageStorage, SOP, UID.ExplicitVRLittleEndian));
    }

    @Test
    void fixedRoutePlacesTheInstanceForItsPartner() throws Exception {
        Path temp = received(TestDatasets.ct(STUDY, SERIES, SOP));

        AcceptedInstance accepted = accept(INPUT, "IU_TO_B", temp, null);

        assertThat(accepted.destinations()).containsExactly("box-b");
        assertThat(accepted.studyUid()).isEqualTo(STUDY);
        assertThat(stored("IU_TO_B", "box-b")).hasSize(1);
        assertThat(temp).as("fichier temporaire rangé").doesNotExist();
        assertThat(assembler.pendingStudies()).isEqualTo(1);
    }

    @Test
    void routingRulesAndCentralInputChooseThePartners() throws Exception {
        assertThat(accept(INPUT, "IU_AUTO", received(TestDatasets.ct(STUDY, SERIES, SOP)), null)
                .destinations()).as("règle de routage").containsExactly("box-c");

        AcceptedInstance both = accept(central(List.of("box-d", "box-e", "box-d")), "IU_CENTRAL",
                received(TestDatasets.ct(STUDY, SERIES, SOP)), null);

        assertThat(both.destinations()).as("sans doublon").containsExactly("box-d", "box-e");
        assertThat(stored("IU_CENTRAL", "box-d")).hasSize(1);
        assertThat(stored("IU_CENTRAL", "box-e")).hasSize(1);
    }

    @Test
    void refusedInstancesAreDeleted() throws Exception {
        Attributes mr = TestDatasets.ct(STUDY, SERIES, SOP);
        mr.setString(Tag.Modality, VR.CS, "MR");
        Attributes otherClass = TestDatasets.ct(STUDY, SERIES, SOP);
        otherClass.setString(Tag.SOPClassUID, VR.UI, UID.MRImageStorage);

        assertRefused(INPUT, "IU_AUTO", mr, null, Status.ProcessingFailure, "Aucune règle");
        assertRefused(INPUT, "IU_TO_B", otherClass, null, Status.CannotUnderstand, "SOP Class UID");
        assertRefused(INPUT, "IU_TO_B", TestDatasets.ct(STUDY, SERIES, SOP), "2.25.9",
                InstanceIntake.STUDY_MISMATCH, "autre étude");
        assertRefused(central(List.of()), "IU_CENTRAL", TestDatasets.ct(STUDY, SERIES, SOP), null,
                Status.ProcessingFailure, "Aucun partenaire");
        assertThat(assembler.pendingStudies()).isZero();
    }

    @Test
    void aFailedCopyLeavesNothingBehind() throws Exception {
        // Le dossier du second partenaire ne peut pas être créé : rien n'est rattaché, la première copie est retirée.
        Files.createDirectories(storage.resolve("IU_CENTRAL"));
        Files.writeString(storage.resolve("IU_CENTRAL/box-e"), "pas un dossier");

        assertRefused(central(List.of("box-d", "box-e")), "IU_CENTRAL",
                TestDatasets.ct(STUDY, SERIES, SOP), null, Status.ProcessingFailure, null);
        assertThat(stored("IU_CENTRAL", "box-d")).isEmpty();
        assertThat(assembler.pendingStudies()).isZero();
    }

    @Test
    void anInstanceThatCannotBeForcedToDiskIsRefusedAndRemoved() throws Exception {
        Path target = store.finalPath("IU_TO_B", "box-b", STUDY, SERIES, SOP);
        // Échec après la mise en place du fichier : il ne doit pas rester, le PACS renverra l'instance.
        IncomingStore failing = new IncomingStore(storage, path -> {
            if (path.equals(target.getParent())) {
                throw new IOException("disque en panne");
            }
        });
        intake = new InstanceIntake(failing, assembler);

        assertRefused(INPUT, "IU_TO_B", TestDatasets.ct(STUDY, SERIES, SOP), null, Status.ProcessingFailure, null);
        assertThat(stored("IU_TO_B", "box-b")).isEmpty();
        assertThat(assembler.pendingStudies()).isZero();
    }

    @Test
    void anInstanceSentAgainKeepsOnlyItsLastVersionWhileItWaits() throws Exception {
        accept(INPUT, "IU_TO_B", received(TestDatasets.ct(STUDY, SERIES, SOP)), null);
        Path first = stored("IU_TO_B", "box-b").getFirst();

        accept(INPUT, "IU_TO_B", received(TestDatasets.ct(STUDY, SERIES, SOP)), null);

        assertThat(stored("IU_TO_B", "box-b")).hasSize(1).doesNotContain(first);
    }

    @Test
    void aRefusedResendLeavesTheAcceptedVersionInPlace() throws Exception {
        CentralInput both = central(List.of("box-d", "box-e"));
        accept(both, "IU_CENTRAL", received(TestDatasets.ct(STUDY, SERIES, SOP)), null);
        List<Path> before = stored("IU_CENTRAL", "box-d");
        intake = new InstanceIntake(new IncomingStore(storage, path -> {
            if (path.toString().contains("box-e")) {
                throw new IOException("disque en panne");
            }
        }), assembler);

        assertRefused(both, "IU_CENTRAL", TestDatasets.ct(STUDY, SERIES, SOP), null, Status.ProcessingFailure, null);

        assertThat(stored("IU_CENTRAL", "box-d")).isEqualTo(before);
        assertThat(stored("IU_CENTRAL", "box-e")).hasSize(1);
    }

    private void assertRefused(CentralInput central, String calledAet, Attributes dataset,
                               String expectedStudy, int status, String message) throws IOException {
        Path temp = received(dataset);
        assertThatThrownBy(() -> accept(central, calledAet, temp, expectedStudy))
                .isInstanceOfSatisfying(DicomServiceException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(status);
                    if (message != null) {
                        assertThat(e.getMessage()).contains(message);
                    }
                });
        assertThat(temp).as("instance refusée supprimée").doesNotExist();
    }

    /** Configuration centralisée qui accepte tout et désigne ces partenaires. */
    private static CentralInput central(List<String> partners) {
        return new CentralInput() {
            @Override
            public boolean callingAllowed(String callingAet, InetAddress from) {
                return true;
            }

            @Override
            public boolean calledKnown(String calledAet) {
                return true;
            }

            @Override
            public List<String> destinations(String source, String calledAet, Attributes dataset) {
                return partners;
            }
        };
    }

    @Test
    void aFileMeantToExhaustTheStackIsRefusedAndRemoved() throws Exception {
        Attributes dataset = TestDatasets.ct(STUDY, SERIES, SOP);
        dataset.remove(Tag.PixelData);
        Path temp = HostileFiles.write(store.newTempFile(), dataset, UID.ExplicitVRLittleEndian,
                HostileFiles.nested(20_000));

        assertThatThrownBy(() -> accept(INPUT, "IU_TO_B", temp, null)).isInstanceOf(DicomServiceException.class)
                .hasMessageContaining("imbriquées");
        assertThat(temp).doesNotExist();
    }

    @Test
    void aFileCutInItsPixelsIsRefusedAndRemoved() throws Exception {
        // Acceptée ici, elle ferait refuser l'étude entière à la restitution, chez le destinataire.
        Path temp = received(TestDatasets.ct(STUDY, SERIES, SOP));
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 100);
        }

        assertThatThrownBy(() -> accept(INPUT, "IU_TO_B", temp, null))
                .isInstanceOfSatisfying(DicomServiceException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(Status.CannotUnderstand))
                .hasMessageContaining("tronqué");
        assertThat(temp).doesNotExist();
        assertThat(stored("IU_TO_B", "box-b")).isEmpty();
        assertThat(assembler.pendingStudies()).isZero();
    }
}
