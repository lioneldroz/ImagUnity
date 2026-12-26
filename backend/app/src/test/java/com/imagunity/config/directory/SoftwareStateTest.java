package com.imagunity.config.directory;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.SoftwareState;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Logiciel annoncé par la box, d'après les propriétés que lui passe le lanceur (deploy/box-systemd/bin/demarrer.sh). */
class SoftwareStateTest {

    @Test
    void theLauncherTellsTheVersionAndTheLastRejectedOne() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("imagunity.release.version", "0.15.0")
                .withProperty("imagunity.release.sequence", "30")
                .withProperty("imagunity.release.rejected-version", "0.16.0")
                .withProperty("imagunity.release.rejected-sequence", "31");
        assertThat(DirectoryConfiguration.software(environment))
                .isEqualTo(new SoftwareState("0.15.0", 30, "0.16.0", 31));

        environment.withProperty("imagunity.release.rejected-version", "-")
                .withProperty("imagunity.release.rejected-sequence", "0");
        assertThat(DirectoryConfiguration.software(environment)).isEqualTo(new SoftwareState("0.15.0", 30, null, 0));
    }

    @Test
    void withoutLauncherTheVersionIsNotVerified() {
        assertThat(DirectoryConfiguration.software(new MockEnvironment()))
                .isEqualTo(new SoftwareState("dev", 0, null, 0));
    }
}
