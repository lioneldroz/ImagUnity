package com.imagunity.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Lecture d'un fichier DICOM avec une mémoire bornée. */
class DicomFilesTest {

    private static final String LE = UID.ExplicitVRLittleEndian;

    @TempDir
    Path dir;

    private Attributes dataset;

    @BeforeEach
    void setUp() {
        dataset = TestDatasets.ct("2.25.1", "2.25.1.1", "2.25.1.1.1");
        dataset.remove(Tag.PixelData);
    }

    private Attributes read(HostileFiles.Content content) throws IOException {
        return read(HostileFiles.write(dir.resolve("f.dcm"), dataset, LE, content), 1L << 32);
    }

    private static Attributes read(Path file, long maxInflated) throws IOException {
        try (DicomInputStream in = DicomFiles.open(file, maxInflated)) {
            return in.readDataset();
        }
    }

    @Test
    void ordinaryFieldsAreKeptAndSequencesReadThrough() throws IOException {
        Sequence sequence = dataset.newSequence(Tag.ReferencedStudySequence, 2);
        for (int i = 0; i < 2; i++) {
            Attributes item = new Attributes();
            item.setString(Tag.ReferencedSOPInstanceUID, VR.UI, "2.25.9");
            item.newSequence(Tag.PurposeOfReferenceCodeSequence, 1).add(new Attributes());
            sequence.add(item);
        }

        Attributes read = read(out -> { });

        assertThat(read.getString(Tag.StudyInstanceUID)).isEqualTo("2.25.1");
        assertThat(read.getString(Tag.Modality)).isEqualTo("CT");
        assertThat(read.contains(Tag.ReferencedStudySequence)).isTrue();
        assertThat(read.getString(Tag.PatientName)).as("champ placé après la séquence").isEqualTo("Test^Synthetique");
    }

    @Test
    void largeValuesAndFragmentsAreReadThroughButNotKept() throws IOException {
        byte[] large = new byte[DicomFiles.MAX_VALUE + 2];
        byte[] item = {(byte) 0xFE, (byte) 0xFF, 0x00, (byte) 0xE0, 2, 0, 0, 0, 1, 2};
        byte[] end = {(byte) 0xFE, (byte) 0xFF, (byte) 0xDD, (byte) 0xE0, 0, 0, 0, 0};

        Attributes read = read(out -> {
            out.write(HostileFiles.header(0x1001, "UT", large.length));
            out.write(large);
            out.write(HostileFiles.header(0x1002, "OB", -1));
            out.write(item);
            out.write(item);
            out.write(end);
            out.write(HostileFiles.header(0x1003, "UT", 2));
            out.write(new byte[] {'o', 'k'});
        });

        assertThat(read.contains(0x00411001)).isFalse();
        assertThat(read.contains(0x00411002)).isFalse();
        assertThat(read.getString(0x00411003)).isEqualTo("ok");
    }

    @Test
    void sequencesNestedTooDeepAreRefused() {
        assertThatThrownBy(() -> read(HostileFiles.nested(DicomFiles.MAX_DEPTH + 1)))
                .hasMessageContaining("imbriquées");
    }

    @Test
    void fragmentsWithoutLengthAreRefused() {
        byte[] openItem = {(byte) 0xFE, (byte) 0xFF, 0x00, (byte) 0xE0, -1, -1, -1, -1};

        assertThatThrownBy(() -> read(out -> {
            out.write(HostileFiles.header(0x1001, "OB", -1));
            out.write(openItem);
        })).hasMessageContaining("Fragment");
    }

    @Test
    void tooManyFieldsAreRefused() {
        byte[] value = new byte[DicomFiles.MAX_VALUE];

        assertThatThrownBy(() -> read(out -> {
            for (int i = 0; i < 600; i++) { // 37 Mo de valeurs, chacune assez courte pour être gardée
                out.write(HostileFiles.header(0x1001 + i, "OB", value.length));
                out.write(value);
            }
        })).hasMessageContaining("En-tête DICOM trop volumineux");
    }

    @Test
    void aCompressedDatasetCannotInflateWithoutLimit() throws IOException {
        Path inflating = HostileFiles.deflated(dir.resolve("gonfle.dcm"), dataset, out -> {
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < 3; i++) {
                out.write(HostileFiles.header(0x1001 + i, "OB", zeros.length));
                out.write(zeros);
            }
        });
        assertThat(inflating.toFile().length()).isLessThan(20_000);
        assertThat(read(inflating, 1L << 22).getString(Tag.Modality)).isEqualTo("CT");
        assertThatThrownBy(() -> read(inflating, 1L << 20)).hasMessageContaining("décompressé");
    }
}
