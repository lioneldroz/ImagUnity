package com.imagunity.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundTransfer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JdbcInboundRepositoryTest {

    private final JdbcInboundRepository repository = new JdbcInboundRepository(TestDatabase.migrated());
    private final Instant t0 = Instant.parse("2026-11-11T12:00:00Z");

    private InboundTransfer announced(String peer, String group) {
        return InboundTransfer.announced(UUID.randomUUID(), peer, group, "2.25.1", 2, "{\"type\":\"x\"}",
                t0, t0);
    }

    @Test
    void savesAndUpdatesFiles() {
        InboundFile downloading = new InboundFile(7, "box-a", "g-1-of-1.tar.zst", 100, InboundFile.State.DOWNLOADING,
                null, t0);
        repository.saveFile(downloading);
        assertThat(repository.findFile(7)).contains(downloading);

        InboundFile downloaded = downloading.downloaded(Path.of("inbox", "7-g-1-of-1.tar.zst"), t0.plusSeconds(5));
        repository.saveFile(downloaded);

        assertThat(repository.findFile(7)).contains(downloaded);
        assertThat(repository.findFile(8)).isEmpty();
    }

    @Test
    void findsFilesByPeerAndNameMostRecentFirst() {
        repository.saveFile(new InboundFile(1, "box-a", "g-1-of-1.tar.zst", 1, InboundFile.State.FAILED, null, t0));
        repository.saveFile(new InboundFile(2, "box-a", "g-1-of-1.tar.zst", 1, InboundFile.State.DOWNLOADED,
                Path.of("x"), t0.plusSeconds(1)));
        repository.saveFile(new InboundFile(3, "box-c", "g-1-of-1.tar.zst", 1, InboundFile.State.DOWNLOADED,
                Path.of("y"), t0));

        assertThat(repository.findFiles("box-a", "g-1-of-1.tar.zst"))
                .extracting(InboundFile::transportFileId).containsExactly(2L, 1L);
        assertThat(repository.findFiles("box-a", "autre")).isEmpty();
        assertThat(repository.findFiles(InboundFile.State.DOWNLOADED)).as("du plus ancien au plus récent")
                .extracting(InboundFile::transportFileId).containsExactly(3L, 2L);
        assertThat(repository.findFiles(InboundFile.State.CONSUMED)).isEmpty();
    }

    @Test
    void savesAndFindsTransfers() {
        InboundTransfer transfer = announced("box-a", "g1");
        repository.saveTransfer(transfer);
        repository.saveTransfer(announced("box-c", "g2"));

        assertThat(repository.findTransfer("box-a", transfer.transferId())).contains(transfer);
        assertThat(repository.findTransfer("box-c", transfer.transferId())).isEmpty();
        assertThat(repository.findTransferByGroup("box-a", "g1")).contains(transfer);
        assertThat(repository.findTransferByGroup("box-a", "g2")).isEmpty();
        assertThat(repository.findTransfers(InboundTransfer.State.ANNOUNCED)).hasSize(2);
    }

    @Test
    void updatesTransferState() {
        InboundTransfer transfer = announced("box-a", "g1");
        repository.saveTransfer(transfer);

        repository.saveTransfer(transfer.failed("empreinte différente", t0.plusSeconds(3)));

        InboundTransfer read = repository.findTransfer("box-a", transfer.transferId()).orElseThrow();
        assertThat(read.state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(read.errorMessage()).isEqualTo("empreinte différente");
        assertThat(read.announcement()).isEqualTo("{\"type\":\"x\"}");
        assertThat(repository.findTransfers(InboundTransfer.State.ANNOUNCED)).isEmpty();
        assertThat(repository.findTransfers(InboundTransfer.State.FAILED)).hasSize(1);
    }

    @Test
    void findsFinishedTransfersAwaitingTheirAck() {
        InboundTransfer pending = announced("box-a", "g1");
        InboundTransfer restored = announced("box-a", "g2").partRestored(1, 6, 6, t0).restored(t0.plusSeconds(1));
        InboundTransfer failed = announced("box-a", "g3").failed("x", t0.plusSeconds(2));
        InboundTransfer acked = announced("box-a", "g4").partRestored(1, 1, 1, t0).restored(t0)
                .acknowledged(t0.plusSeconds(3));
        for (InboundTransfer t : List.of(pending, restored, failed, acked)) {
            repository.saveTransfer(t);
        }

        assertThat(repository.findAwaitingAck()).containsExactly(restored, failed);
        InboundTransfer read = repository.findTransfer("box-a", acked.transferId()).orElseThrow();
        assertThat(read.ackSent()).isTrue();
        assertThat(read.restoredInstances()).isEqualTo(1);
    }

    @Test
    void listsRecentTransfersAndCountsThemByState() {
        InboundTransfer first = announced("box-a", "g1");
        InboundTransfer second = announced("box-a", "g2").partRestored(1, 3, 3, t0).restored(t0.plusSeconds(9));
        InboundTransfer third = announced("box-c", "g3").failed("x", t0.plusSeconds(4));
        repository.saveTransfer(first);
        repository.saveTransfer(second);
        repository.saveTransfer(third);

        assertThat(repository.findRecentTransfers(2)).containsExactly(second, third);
        assertThat(repository.countTransfersByState()).containsOnly(
                Map.entry(InboundTransfer.State.ANNOUNCED, 1L),
                Map.entry(InboundTransfer.State.RESTORED, 1L),
                Map.entry(InboundTransfer.State.FAILED, 1L));
    }

    @Test
    void syncedRecordsSurviveABrutalStop() throws Exception {
        TestDatabase.writtenOnceForced("inbound_transfer", database -> {
            JdbcInboundRepository live = new JdbcInboundRepository(database);
            live.saveTransfer(announced("box-a", "g1"));
            return live::sync;
        });
    }

    /** La console relit les derniers transferts sans cesse, et la table n'est jamais purgée. */
    @Test
    void recentTransfersAreReadFromAnIndex() {
        assertThat(TestDatabase.plan(TestDatabase.migrated(),
                "SELECT * FROM inbound_transfer ORDER BY updated_at DESC, created_at DESC LIMIT 50"))
                .containsIgnoringCase("idx_inbound_transfer_recent").contains("index sorted");
    }

    private InboundTransfer saved(InboundTransfer.State state, boolean ackSent, Instant updatedAt) {
        InboundTransfer transfer = new InboundTransfer(UUID.randomUUID(), "box-a", UUID.randomUUID().toString(),
                "2.25.1", 1, "{}", state, null, t0, updatedAt, 0, ackSent, List.of(), 1);
        repository.saveTransfer(transfer);
        return transfer;
    }

    @Test
    void onlyOldReceptionsThatOweNothingAreDeleted() {
        Instant old = t0.minusSeconds(1);
        List<InboundTransfer> kept = List.of(saved(InboundTransfer.State.ANNOUNCED, false, old),
                saved(InboundTransfer.State.RESTORED, false, old), saved(InboundTransfer.State.FAILED, false, old),
                saved(InboundTransfer.State.RESTORED, true, t0), saved(InboundTransfer.State.FAILED, true, t0));
        saved(InboundTransfer.State.RESTORED, true, old);
        saved(InboundTransfer.State.FAILED, true, old);

        assertThat(repository.deleteFinishedTransfers(t0, 1)).isEqualTo(1);
        assertThat(repository.deleteFinishedTransfers(t0, 5)).isEqualTo(1);
        assertThat(repository.deleteFinishedTransfers(t0, 5)).isZero();
        assertThat(repository.findRecentTransfers(10)).containsExactlyInAnyOrderElementsOf(kept);
    }

    @Test
    void onlyOldFilesGoneFromTheDiskAreDeleted() {
        long id = 0;
        for (InboundFile.State state : InboundFile.State.values()) {
            repository.saveFile(new InboundFile(++id, "box-a", "vieux", 1, state, Path.of("x"), t0.minusSeconds(1)));
            repository.saveFile(new InboundFile(++id, "box-a", "recent", 1, state, Path.of("x"), t0));
        }

        assertThat(repository.deleteFinishedFiles(t0, 1)).isEqualTo(1);
        assertThat(repository.deleteFinishedFiles(t0, 5)).isEqualTo(1);
        assertThat(repository.findFiles("box-a", "recent")).hasSize(InboundFile.State.values().length);
        assertThat(repository.findFiles("box-a", "vieux")).extracting(InboundFile::state)
                .containsExactlyInAnyOrder(InboundFile.State.DOWNLOADING, InboundFile.State.DOWNLOADED);
    }
}
