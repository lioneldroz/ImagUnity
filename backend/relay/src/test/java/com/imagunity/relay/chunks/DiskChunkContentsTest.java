package com.imagunity.relay.chunks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.domain.storage.DurableFiles;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Morceaux sur disque : rien n'est annoncé reçu avant d'être vraiment écrit. Données synthétiques. */
class DiskChunkContentsTest {

    @TempDir
    Path dir;

    @Test
    void aChunkIsForcedToDiskBeforeItIsReportedReceived() throws Exception {
        List<Path> forced = new ArrayList<>();
        DiskChunkContents contents = new DiskChunkContents(dir, path -> {
            forced.add(path);
            DurableFiles.force(path);
        });
        IncomingChunks.Received received = new IncomingChunks(dir).receive(
                new ByteArrayInputStream(new byte[] {1, 2, 3}), 10);

        contents.commit(received, "abcdef");

        assertThat(forced).as("contenu avant sa mise en place, puis les dossiers qui le désignent")
                .containsExactly(received.temp(), dir.resolve("ab"), dir);
        assertThat(contents.holds("abcdef", 3)).isTrue();
    }

    @Test
    void aDiskThatCannotForceRefusesTheChunk() throws Exception {
        DiskChunkContents contents = new DiskChunkContents(dir, path -> {
            throw new IOException("disque en panne");
        });
        IncomingChunks.Received received = new IncomingChunks(dir).receive(
                new ByteArrayInputStream(new byte[] {1, 2, 3}), 10);

        assertThatThrownBy(() -> contents.commit(received, "abcdef")).hasMessage("disque en panne");
        assertThat(contents.holds("abcdef", 3)).isFalse();
        assertThat(Files.exists(dir.resolve("ab").resolve("abcdef"))).isFalse();
    }
}
