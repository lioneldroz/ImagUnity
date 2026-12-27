package com.imagunity.config.directory;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.LauncherState;
import com.imagunity.directory.SoftwareState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
        assertThat(new SoftwareReader(environment).get())
                .isEqualTo(new SoftwareState("0.15.0", 30, "0.16.0", 31));

        environment.withProperty("imagunity.release.rejected-version", "-")
                .withProperty("imagunity.release.rejected-sequence", "0");
        assertThat(new SoftwareReader(environment).get()).isEqualTo(new SoftwareState("0.15.0", 30, null, 0));
    }

    @Test
    void theLauncherIsReadAgainForEachReport(@TempDir Path releases) throws IOException {
        SoftwareReader reader = new SoftwareReader(new MockEnvironment()
                .withProperty("imagunity.release.dir", releases.toString()));
        assertThat(reader.get().launcher()).as("Docker : pas de fichier").isNull();

        Path file = Files.createDirectories(releases.resolve("lanceur")).resolve("en-place.json");
        Files.writeString(file, "{\"version\":\"0.15.0\",\"sequence\":2,\"rejectedVersion\":\"0.16.0\","
                + "\"rejectedSequence\":3,\"base\":1,\"serverReadAt\":\"2026-12-27T03:00:00Z\",\"futur\":true}");
        assertThat(reader.get().launcher()).isEqualTo(new LauncherState("0.15.0", 2, "0.16.0", 3, 1,
                Instant.parse("2026-12-27T03:00:00Z")));
        Files.writeString(file, "{");
        assertThat(reader.get()).as("illisible : le compte rendu part quand même")
                .isEqualTo(new SoftwareState("dev", 0, null, 0));
    }

    @Test
    void withoutLauncherTheVersionIsNotVerified() {
        assertThat(new SoftwareReader(new MockEnvironment()).get())
                .isEqualTo(new SoftwareState("dev", 0, null, 0));
    }
}
