package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.message.ReceiveQueue;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Les états qui portent des clés privées ne les montrent pas une fois écrits dans un journal. */
class SecretsInTextTest {

    @Test
    void privateKeysAreHiddenFromTextButKeptInFiles() {
        ReceiveQueue queue = new ReceiveQueue("https://relais.example", "depot", "SECRET-1", "SECRET-2");
        IuFileUploader.UploadState state = new IuFileUploader.UploadState("transfert", "paquet.iu1",
                "https://relais.example", 1, 1, "empreinte", Instant.EPOCH, List.of(new IuFileUploader.ChunkState(0,
                "empreinte", "emetteur", "SECRET-3", "retrait", "SECRET-4", false)), "SECRET-5");

        assertThat(queue.toString()).contains("relais.example", "depot").doesNotContain("SECRET");
        assertThat(state.toString()).contains("paquet.iu1", "emetteur").doesNotContain("SECRET");
        assertThat(queue.toJson()).contains("SECRET-1", "SECRET-2");
        assertThat(state.toJson()).contains("SECRET-3", "SECRET-4", "SECRET-5");
    }
}
