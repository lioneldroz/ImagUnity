package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.transport.iu.file.IuFileUploader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Avancement par morceau : noté à part, relu avec l'état, même après une coupure pendant l'écriture. */
class IuStoreProgressTest {

    private static final String R1 = "https://relais-1.example";
    private static final String R2 = "https://relais-2.example";

    @TempDir
    Path dir;
    private IuStore store;

    @BeforeEach
    void open() {
        store = new IuStore(dir);
    }

    private static IuFileUploader.UploadState copy(String relay) {
        return new IuFileUploader.UploadState("t", "p", relay, 1, 20, "00", Instant.EPOCH,
                IntStream.range(0, 20).mapToObj(i -> new IuFileUploader.ChunkState(i, "00", "e", "k", "d", "k", false))
                        .toList());
    }

    private static List<Integer> uploaded(IuFileUploader.UploadState state) {
        return state.chunks().stream().filter(IuFileUploader.ChunkState::uploaded)
                .map(IuFileUploader.ChunkState::index).toList();
    }

    private IuStore.Incoming incoming(String target, List<Integer> done, IuStore.Status status) {
        return new IuStore.Incoming(2, 1, new UUID(0, 1), "t", null, "{}", target, done, status, Instant.EPOCH);
    }

    @Test
    void uploadedChunksAreNotedPerRelayWithoutRewritingTheState() throws Exception {
        store.save(new IuStore.Outgoing(1, 1, new UUID(0, 1), "x", copy(R1), false, Instant.EPOCH, true,
                List.of(copy(R2)), null));
        byte[] state = Files.readAllBytes(dir.resolve("envois/1.json"));
        store.markUploaded(1, R1, 0);
        store.markUploaded(1, R2, 0);
        store.markUploaded(1, R2, 13);
        assertThat(Files.readAllBytes(dir.resolve("envois/1.json"))).as("état non réécrit").isEqualTo(state);

        IuStore.Outgoing read = new IuStore(dir).outgoing(1).orElseThrow();
        assertThat(uploaded(read.state())).containsExactly(0);
        assertThat(uploaded(read.copies().getFirst())).containsExactly(0, 13);
        assertThat(store.outgoing()).containsExactly(read);

        store.save(read);
        assertThat(dir.resolve("envois/1.avancement")).as("repris dans l'état").doesNotExist();
        assertThat(store.outgoing(1)).contains(read);
        store.markUploaded(1, R1, 1);
        store.deleteOutgoing(1);
        assertThat(dir.resolve("envois")).isEmptyDirectory();
    }

    @Test
    void aWriteCutShortIsNeverReadAsAnotherChunk() throws Exception {
        store.save(incoming("a", List.of(), IuStore.Status.DOWNLOADING));
        store.markReceived(2, 3);
        Files.writeString(dir.resolve("receptions/2.avancement"), "\n1", StandardOpenOption.APPEND); // coupure
        assertThat(store.incoming(2).orElseThrow().done()).containsExactly(3);
        store.markReceived(2, 15);
        assertThat(store.incoming(2).orElseThrow().done()).as("ni 1 ni 115").containsExactly(3, 15);
    }

    @Test
    void theProgressOfAnotherTargetIsForgotten() {
        store.save(incoming("a", List.of(), IuStore.Status.DOWNLOADING));
        store.markReceived(2, 3);
        store.save(incoming("b", List.of(), IuStore.Status.DOWNLOADING));
        assertThat(store.incoming(2).orElseThrow().done()).isEmpty();
        store.markReceived(2, 4);
        store.save(store.incoming(2).orElseThrow().with(IuStore.Status.FAILED));
        assertThat(store.incoming(2).orElseThrow().done()).as("gardé pour une reprise").containsExactly(4);
        store.markReceived(2, 5);
        store.deleteIncoming(2);
        assertThat(dir.resolve("receptions")).isEmptyDirectory();
    }
}
