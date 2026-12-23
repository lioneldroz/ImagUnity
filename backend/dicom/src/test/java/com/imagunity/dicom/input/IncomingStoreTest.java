package com.imagunity.dicom.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.dicom.TestDatasets;
import com.imagunity.domain.exam.ReceivedFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IncomingStoreTest {

    @TempDir
    Path root;

    private IncomingStore store;

    @BeforeEach
    void setUp() throws IOException {
        store = new IncomingStore(root);
        store.initialize();
    }

    @Test
    void initializeRemovesInterruptedReceptions() throws IOException {
        Path part = Files.writeString(store.newTempFile(), "incomplet");

        store.initialize();

        assertThat(part).doesNotExist();
    }

    @Test
    void unexpectedDirectoryInTempDoesNotPreventStartup() throws IOException {
        Path part = Files.writeString(store.newTempFile(), "incomplet");
        Path copied = Files.createDirectories(root.resolve(".tmp").resolve("copie-manuelle"));
        Files.writeString(copied.resolve("fichier"), "x");

        store.initialize();

        assertThat(part).doesNotExist();
        assertThat(copied).as("laissé en place").isDirectory();
    }

    @Test
    void unreadableDirectoryDoesNotPreventRecovery() throws IOException {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "droits POSIX nécessaires");
        writePart10(store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1"), "2.25.1.1.1");
        Path locked = store.finalPath("IU_TO_B", "box-c", "2.25.1", "2.25.1.1", "2.25.1.1.2").getParent();
        writePart10(locked.resolve("2.25.1.1.2.dcm"), "2.25.1.1.2");
        Set<PosixFilePermission> before = Files.getPosixFilePermissions(locked);
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            Assumptions.assumeFalse(Files.isReadable(locked), "droits ignorés (administrateur)");

            assertThat(store.recover()).as("le reste est repris").singleElement()
                    .satisfies(r -> assertThat(r.destination()).isEqualTo("box-b"));
        } finally {
            Files.setPosixFilePermissions(locked, before);
        }
    }

    @Test
    void finalPathCannotEscapeTheRoot() {
        assertThatThrownBy(() -> store.finalPath("..", "..", "..", "..", "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recoversInstancesWithTheirMetadata() throws IOException {
        Path file = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        writePart10(file, "2.25.1.1.1");

        var recovered = store.recover();

        assertThat(recovered).singleElement().satisfies(r -> {
            assertThat(r.calledAet()).isEqualTo("IU_TO_B");
            assertThat(r.destination()).isEqualTo("box-b");
            assertThat(r.studyInstanceUid()).isEqualTo("2.25.1");
            assertThat(r.instance().seriesInstanceUid()).isEqualTo("2.25.1.1");
            assertThat(r.instance().sopInstanceUid()).isEqualTo("2.25.1.1.1");
            assertThat(r.instance().sopClassUid()).isEqualTo(UID.CTImageStorage);
            assertThat(r.instance().transferSyntaxUid()).isEqualTo(UID.ExplicitVRLittleEndian);
        });
    }

    @Test
    void eachReceptionHasItsOwnFileNewerThanThoseOnDisk() throws IOException {
        Path first = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        Path second = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        assertThat(ReceivedFiles.version(second)).isGreaterThan(ReceivedFiles.version(first));

        // Horloge reculée depuis la dernière réception : la suivante reste la plus récente.
        long future = System.currentTimeMillis() + 3_600_000;
        writePart10(first.resolveSibling(ReceivedFiles.name("2.25.1.1.1", future)), "2.25.1.1.1");
        IncomingStore restarted = new IncomingStore(root);
        assertThat(restarted.recover()).singleElement()
                .satisfies(r -> assertThat(r.instance().sopInstanceUid()).isEqualTo("2.25.1.1.1"));
        assertThat(ReceivedFiles.version(restarted.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1")))
                .isGreaterThan(future);
    }

    @Test
    void recoversInstancesStoredByEarlierVersionsWithoutPartner() throws IOException {
        Path legacy = root.resolve("IU_TO_B").resolve("2.25.1").resolve("2.25.1.1").resolve("2.25.1.1.1.dcm");
        writePart10(legacy, "2.25.1.1.1");

        assertThat(store.recover()).singleElement().satisfies(r -> {
            assertThat(r.destination()).isNull();
            assertThat(r.studyInstanceUid()).isEqualTo("2.25.1");
            assertThat(r.instance().seriesInstanceUid()).isEqualTo("2.25.1.1");
        });
    }

    @Test
    void copiesAnInstanceForAnotherPartner() throws IOException {
        Path source = store.finalPath("IU_AUTO", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        writePart10(source, "2.25.1.1.1");
        Path copy = store.finalPath("IU_AUTO", "box-c", "2.25.1", "2.25.1.1", "2.25.1.1.1");

        store.copy(source, copy);
        Files.delete(source);

        assertThat(copy).exists();
        assertThat(store.recover()).singleElement().satisfies(r -> assertThat(r.destination()).isEqualTo("box-c"));
    }

    @Test
    void recoveryIgnoresUnexpectedFiles() throws IOException {
        Files.writeString(root.resolve("racine.dcm"), "x");                       // mauvaise profondeur
        Files.createDirectories(root.resolve("IU_TO_B"));
        Files.writeString(root.resolve("IU_TO_B").resolve("niveau1.dcm"), "x");  // mauvaise profondeur
        Path notes = root.resolve("IU_TO_B").resolve("2.25.1").resolve("2.25.1.1");
        Files.createDirectories(notes);
        Files.writeString(notes.resolve("notes.txt"), "x");                        // pas un .dcm
        Path temp = root.resolve(".tmp").resolve("a").resolve("b");
        Files.createDirectories(temp);
        Files.writeString(temp.resolve("c.dcm"), "x");                            // sous .tmp

        assertThat(store.recover()).isEmpty();
    }

    @Test
    void recoveryIgnoresUnreadableInstances() throws IOException {
        Path garbage = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        Files.createDirectories(garbage.getParent());
        Files.write(garbage, new byte[] {1, 2, 3});

        Path noMeta = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.2");
        try (DicomOutputStream out = new DicomOutputStream(Files.newOutputStream(noMeta), UID.ExplicitVRLittleEndian)) {
            out.writeDataset(null, TestDatasets.ct("2.25.1", "2.25.1.1", "2.25.1.1.2"));
        }

        assertThat(store.recover()).isEmpty();
    }

    private static void writePart10(Path file, String sopInstanceUid) throws IOException {
        Files.createDirectories(file.getParent());
        var dataset = TestDatasets.ct("2.25.1", "2.25.1.1", sopInstanceUid);
        var fmi = dataset.createFileMetaInformation(UID.ExplicitVRLittleEndian);
        try (DicomOutputStream out = new DicomOutputStream(file.toFile())) {
            out.writeDataset(fmi, dataset);
        }
    }

    @Test
    void aStoredInstanceIsForcedToDiskWithItsDirectories() throws IOException {
        List<Path> forced = new ArrayList<>();
        Path target = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        Path temp = store.newTempFile();
        Files.writeString(temp, "x");
        IncomingStore recording = new IncomingStore(root, path -> {
            if (path.equals(temp)) {
                assertThat(target).as("contenu forcé avant la mise en place").doesNotExist();
            } else {
                assertThat(target).as("dossiers forcés après").exists();
            }
            forced.add(path);
        });

        recording.commit(temp, target);

        Path series = target.getParent();
        List<Path> directories = List.of(series, series.getParent(), series.getParent().getParent(),
                series.getParent().getParent().getParent(), recording.root());
        assertThat(forced).first().isEqualTo(temp);
        assertThat(forced.subList(1, forced.size())).containsExactlyElementsOf(directories);

        forced.clear();
        Path copy = target.resolveSibling("2.25.1.1.2.dcm");
        new IncomingStore(root, forced::add).copy(target, copy);
        assertThat(forced).endsWith(directories.toArray(Path[]::new));
    }

    @Test
    void aSeriesDirectoryRemovedMeanwhileIsCreatedAgain() throws IOException {
        // Le ménage d'un paquet terminé supprime les dossiers vides, celui-ci compris, juste avant la mise en place.
        Path target = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");
        Path temp = Files.writeString(store.newTempFile(), "contenu");
        AtomicInteger attempts = new AtomicInteger();

        IncomingStore.inDirectory(target, () -> {
            if (attempts.incrementAndGet() < 3) {
                Files.delete(target.getParent());
                Files.delete(target.getParent().getParent());
            }
            Files.move(temp, target);
        });

        assertThat(target).hasContent("contenu");
        assertThat(attempts).hasValue(3);
    }

    @Test
    void anInstanceThatIsGoneIsReported() {
        Path target = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1");

        assertThatThrownBy(() -> IncomingStore.inDirectory(target, () -> Files.move(store.newTempFile(), target)))
                .isInstanceOf(NoSuchFileException.class);
    }

    @Test
    void instancesStoredDuringTheCleanUpAreNeverRefused() throws Exception {
        // Une seule suppression par instance, comme le vrai ménage, à un moment qui varie : plusieurs de suite
        // épuiseraient les essais sur une machine lente.
        int instances = 2_000;
        AtomicInteger started = new AtomicInteger();
        AtomicInteger cleaned = new AtomicInteger();
        IncomingStore fast = new IncomingStore(root, path -> { });
        Path series = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1.1").getParent();
        Thread cleanUp = Thread.ofPlatform().start(() -> {
            for (int i = 1; i <= instances; i++) {
                while (started.get() < i) {
                    Thread.onSpinWait();
                }
                long from = System.nanoTime();
                while (System.nanoTime() - from < i % 100 * 1_000L) {
                    Thread.onSpinWait();
                }
                series.toFile().delete(); // sans effet s'il n'est pas vide
                cleaned.set(i);
            }
        });
        try {
            for (int i = 1; i <= instances; i++) {
                Path temp = Files.writeString(store.newTempFile(), "x");
                Path target = store.finalPath("IU_TO_B", "box-b", "2.25.1", "2.25.1.1", "2.25.1.1." + i);
                started.set(i);
                fast.commit(temp, target);
                while (cleaned.get() < i) {
                    Thread.onSpinWait();
                }
                Files.delete(target);
            }
        } finally {
            started.set(instances); // après un échec aussi : le ménage va au bout et s'arrête
            cleanUp.join();
        }
    }
}
