package com.imagunity.domain.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileDigestsTest {

    @Test
    void digestsAFile(@TempDir Path dir) throws IOException {
        // Valeur connue de SHA-256("abc") (FIPS 180-4).
        Path file = Files.writeString(dir.resolve("abc"), "abc");

        assertThat(FileDigests.sha256(file))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
