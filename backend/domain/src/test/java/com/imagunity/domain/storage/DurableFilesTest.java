package com.imagunity.domain.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DurableFilesTest {

    @TempDir
    Path dir;

    @Test
    void filesAndDirectoriesAreForcedWithoutChangingThem() throws IOException {
        Path file = Files.writeString(dir.resolve("f"), "contenu");

        DurableFiles.force(file);
        DurableFiles.force(dir);

        assertThat(Files.readString(file)).isEqualTo("contenu");
        assertThatThrownBy(() -> DurableFiles.force(dir.resolve("absent"))).isInstanceOf(IOException.class);
    }

    @Test
    void directoriesAreForcedUpToTheTop() throws IOException {
        List<Path> forced = new ArrayList<>();

        DurableFiles.forceDirectories(dir.resolve("a/b"), dir, forced::add);

        assertThat(forced).containsExactly(dir.resolve("a/b"), dir.resolve("a"), dir);
    }

    @Test
    void aDirectoryOutsideTheTopIsRefused() {
        List<Path> forced = new ArrayList<>();

        assertThatThrownBy(() -> DurableFiles.forceDirectories(Path.of("a/b"), Path.of("a").toAbsolutePath(), forced::add))
                .as("rien ne serait forcé, sans que rien ne le dise").isInstanceOf(IllegalArgumentException.class);
    }
}
