package com.imagunity.dicom.input;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StudyAssemblerTest {

    /** Horloge réglable à la main. */
    private static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-11-11T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private final TestClock clock = new TestClock();
    private final List<ReceivedStudy> completed = new ArrayList<>();
    private final StudyAssembler assembler = new StudyAssembler(clock, Duration.ofSeconds(30),
            TestListener.to(completed::add));

    private static ReceivedInstance instance(String sop, String series) {
        return new ReceivedInstance("1.2.840.10008.5.1.4.1.1.2", sop, series, "1.2.840.10008.1.2.1",
                Path.of(sop + ".dcm"), 100);
    }

    @Test
    void studyIsCompleteAfterIdleTimeout() {
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        clock.advance(Duration.ofSeconds(10));
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.2", "1.1.1"));
        clock.advance(Duration.ofSeconds(29));
        assembler.flushIdle();
        assertThat(completed).isEmpty();

        clock.advance(Duration.ofSeconds(1));
        assembler.flushIdle();

        assertThat(completed).hasSize(1);
        ReceivedStudy study = completed.getFirst();
        assertThat(study.studyInstanceUid()).isEqualTo("1.1");
        assertThat(study.destination()).isEqualTo("box-b");
        assertThat(study.instances()).hasSize(2);
        assertThat(study.totalSize()).isEqualTo(200);
        assertThat(study.lastReceivedAt()).isEqualTo(study.firstReceivedAt().plusSeconds(10));
        assertThat(assembler.pendingStudies()).isZero();
    }

    @Test
    void duplicateInstanceIsCountedOnce() {
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        clock.advance(Duration.ofSeconds(30));
        assembler.flushIdle();

        assertThat(completed.getFirst().instances()).hasSize(1);
    }

    @Test
    void sameStudyToTwoDestinationsGivesTwoStudies() {
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        assembler.add("IU_TO_C", "box-c", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        clock.advance(Duration.ofSeconds(30));
        assembler.flushIdle();

        assertThat(completed).extracting(ReceivedStudy::destination).containsExactlyInAnyOrder("box-b", "box-c");
    }

    @Test
    void countsSeriesAndCollectsCallingAets() {
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        assembler.add("IU_TO_B", "box-b", "STATION_2", "1.1", instance("1.1.2.1", "1.1.2"));
        assembler.add("IU_TO_B", "box-b", null, "1.1", instance("1.1.2.2", "1.1.2"));
        clock.advance(Duration.ofSeconds(30));
        assembler.flushIdle();

        ReceivedStudy study = completed.getFirst();
        assertThat(study.seriesCount()).isEqualTo(2);
        assertThat(study.callingAets()).containsExactlyInAnyOrder("ORTHANC_A", "STATION_2");
    }

    @Test
    void failingListenerDoesNotBlockOtherStudies() {
        List<String> seen = new ArrayList<>();
        StudyAssembler failing = new StudyAssembler(clock, Duration.ofSeconds(30), s -> {
            seen.add(s.studyInstanceUid());
            throw new IllegalStateException("panne simulée");
        });
        failing.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", instance("1.1.1.1", "1.1.1"));
        failing.add("IU_TO_B", "box-b", "ORTHANC_A", "1.2", instance("1.2.1.1", "1.2.1"));
        clock.advance(Duration.ofSeconds(30));
        failing.flushIdle();

        assertThat(seen).containsExactlyInAnyOrder("1.1", "1.2");
    }

    @TempDir
    Path dir;

    private ReceivedInstance onDisk(String sop, long size) throws IOException {
        Path file = dir.resolve(sop + ".dcm");
        Files.writeString(file, "x");
        return new ReceivedInstance("1.2.840.10008.5.1.4.1.1.2", sop, "1.1.1", "1.2.840.10008.1.2.1", file, size);
    }

    @Test
    void aStudyWhoseHandlingFailsIsSignalledAgainWithWhatIsLeft() throws IOException {
        List<ReceivedStudy> seen = new ArrayList<>();
        List<CompletableFuture<Void>> results = new ArrayList<>();
        StudyAssembler retrying = new StudyAssembler(clock, Duration.ofSeconds(30), s -> {
            seen.add(s);
            results.add(new CompletableFuture<>());
            return results.getLast();
        });
        ReceivedInstance handled = onDisk("1.1.1.1", 100);
        retrying.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", handled);
        retrying.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", onDisk("1.1.1.2", 100));
        retrying.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", onDisk("1.1.1.3", 100));
        clock.advance(Duration.ofSeconds(30));
        retrying.flushIdle();
        clock.advance(Duration.ofSeconds(60));
        retrying.flushIdle();
        assertThat(seen).as("prise en charge en cours : pas de second signalement").hasSize(1);

        // Pendant ce temps : une instance prise en charge (fichier supprimé), une autre reçue de nouveau.
        Files.delete(handled.file());
        retrying.add("IU_TO_B", "box-b", "STATION_2", "1.1", version("1.1.1.2", 1, 200));
        results.getFirst().completeExceptionally(new IllegalStateException("base indisponible"));
        clock.advance(Duration.ofSeconds(30));
        retrying.flushIdle();

        assertThat(seen).hasSize(2);
        assertThat(seen.getLast().instances()).extracting(ReceivedInstance::sopInstanceUid)
                .containsExactlyInAnyOrder("1.1.1.2", "1.1.1.3");
        assertThat(seen.getLast().totalSize()).as("version la plus récente gardée").isEqualTo(300);
        assertThat(seen.getLast().callingAets()).containsExactlyInAnyOrder("ORTHANC_A", "STATION_2");

        results.getLast().complete(null);
        clock.advance(Duration.ofSeconds(60));
        retrying.flushIdle();
        assertThat(seen).as("prise en charge réussie : plus de signalement").hasSize(2);
    }

    private ReceivedInstance version(String sop, long version, long size) throws IOException {
        Path file = Files.writeString(dir.resolve(ReceivedFiles.name(sop, version)), "x");
        return new ReceivedInstance("1.2.840.10008.5.1.4.1.1.2", sop, "1.1.1", "1.2.840.10008.1.2.1", file, size);
    }

    @Test
    void theLastVersionReceivedIsKeptWhateverTheOrder() throws IOException {
        ReceivedInstance old = version("1.1.1.1", 1, 100);
        ReceivedInstance last = version("1.1.1.1", 3, 300);
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", old);
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", last);
        ReceivedInstance late = version("1.1.1.1", 2, 200);
        assembler.add("IU_TO_B", "box-b", "ORTHANC_A", "1.1", late);
        ReceivedInstance resumed = version("1.1.1.1", 0, 50);
        assembler.add("IU_TO_B", "box-b", null, "1.1", resumed);
        clock.advance(Duration.ofSeconds(30));
        assembler.flushIdle();

        assertThat(completed.getFirst().instances()).containsExactly(last);
        assertThat(last.file()).exists();
        assertThat(List.of(old, late, resumed)).allSatisfy(i -> assertThat(i.file()).doesNotExist());
    }
}
