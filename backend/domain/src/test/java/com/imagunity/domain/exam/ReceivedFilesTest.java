package com.imagunity.domain.exam;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ReceivedFilesTest {

    @Test
    void theNameGivesBackTheInstanceAndItsVersion() {
        Path file = Path.of("serie", ReceivedFiles.name("2.25.1.1", 1766400000123L));

        assertThat(file.getFileName()).hasToString("2.25.1.1_1766400000123.dcm");
        assertThat(ReceivedFiles.sopInstanceUid(file)).isEqualTo("2.25.1.1");
        assertThat(ReceivedFiles.version(file)).isEqualTo(1766400000123L);
    }

    @Test
    void aFileOfAnEarlierVersionOfTheBoxIsTheOldest() {
        Path file = Path.of("2.25.1.1.dcm");

        assertThat(ReceivedFiles.sopInstanceUid(file)).isEqualTo("2.25.1.1");
        assertThat(ReceivedFiles.version(file)).isZero();
    }
}
