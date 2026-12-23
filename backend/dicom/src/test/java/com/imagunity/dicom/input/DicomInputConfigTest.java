package com.imagunity.dicom.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class DicomInputConfigTest {

    @Test
    void rejectsNonPositiveIdleTimeout() {
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Path.of("x"), Duration.ZERO, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Path.of("x"), Duration.ofSeconds(-1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsInvalidPort() {
        assertThatThrownBy(() -> new DicomInputConfig(null, 0, Path.of("x"), Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Port");
        assertThatThrownBy(() -> new DicomInputConfig(null, 65536, Path.of("x"), Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Port");
    }

    @Test
    void requiresStorageDirAndTimeout() {
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, null, Duration.ofSeconds(1), 0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Path.of("x"), null, 0))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void blankBindAddressMeansEveryInterface() {
        assertThat(new DicomInputConfig("  ", 11112, Path.of("x"), Duration.ofSeconds(1), 0).bindAddress()).isNull();
        assertThat(new DicomInputConfig(null, 11112, Path.of("x"), Duration.ofSeconds(1), 0).bindAddress()).isNull();
        assertThat(new DicomInputConfig(" 10.0.0.5 ", 11112, Path.of("x"), Duration.ofSeconds(1), 0).bindAddress())
                .isEqualTo("10.0.0.5");
    }

    @Test
    void rejectsNegativeMinFreeSpace() {
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Path.of("x"), Duration.ofSeconds(1), -1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Espace disque minimal");
    }
}
