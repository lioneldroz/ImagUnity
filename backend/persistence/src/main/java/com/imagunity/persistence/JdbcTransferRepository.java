package com.imagunity.persistence;

import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link TransferRepository} en SQL (H2 dans la box). */
public final class JdbcTransferRepository implements TransferRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public JdbcTransferRepository(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Override
    public void sync() {
        Sql.sync(jdbc);
    }

    @Override
    public void create(Transfer t) {
        jdbc.sql("INSERT INTO transfer (id, study_uid, called_aet, destination, state, size_bytes, "
                        + "package_group_id, part_count, error_message, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(t.id(), t.studyInstanceUid(), t.calledAet(), t.destination(), t.state().name(), t.sizeBytes(),
                        t.packageGroupId(), t.partCount(), t.errorMessage(), Sql.utc(t.createdAt()),
                        Sql.utc(t.updatedAt()))
                .update();
    }

    @Override
    public void update(Transfer t) {
        int updated = jdbc.sql("UPDATE transfer SET state = ?, package_group_id = ?, part_count = ?, "
                        + "error_message = ?, updated_at = ? WHERE id = ?")
                .params(t.state().name(), t.packageGroupId(), t.partCount(), t.errorMessage(), Sql.utc(t.updatedAt()),
                        t.id())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Transfert inconnu : " + t.id());
        }
    }

    @Override
    public Optional<Transfer> find(UUID id) {
        return jdbc.sql("SELECT * FROM transfer WHERE id = ?").param(id)
                .query(JdbcTransferRepository::transfer).optional();
    }

    @Override
    public List<Transfer> findActive(String studyInstanceUid, String calledAet, String destination) {
        return findByStudy(studyInstanceUid, calledAet, destination).stream()
                .filter(t -> !t.state().isTerminal()).toList();
    }

    @Override
    public List<Transfer> findByStates(Set<TransferState> states) {
        if (states.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT * FROM transfer WHERE state IN (:states) ORDER BY created_at")
                .param("states", states.stream().map(Enum::name).toList())
                .query(JdbcTransferRepository::transfer).list();
    }

    @Override
    public List<Transfer> findRecent(int limit) {
        return jdbc.sql("SELECT * FROM transfer ORDER BY updated_at DESC, created_at DESC LIMIT ?")
                .param(limit).query(JdbcTransferRepository::transfer).list();
    }

    @Override
    public Map<TransferState, Long> countByState() {
        return Sql.countByState(jdbc, "transfer", TransferState.class);
    }

    @Override
    public void saveParts(UUID transferId, List<TransferPart> parts) {
        tx.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM transfer_part WHERE transfer_id = ?").param(transferId).update();
            for (TransferPart p : parts) {
                jdbc.sql("INSERT INTO transfer_part (transfer_id, part_index, part_count, file_path, size_bytes, "
                                + "sha256, transport_file_id, uploaded) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                        .params(transferId, p.index(), p.count(), p.file().toString(), p.size(), p.sha256(),
                                p.transportFileId(), p.uploaded())
                        .update();
            }
        });
    }

    @Override
    public void updatePart(TransferPart p) {
        int updated = jdbc.sql("UPDATE transfer_part SET file_path = ?, size_bytes = ?, sha256 = ?, "
                        + "transport_file_id = ?, uploaded = ? WHERE transfer_id = ? AND part_index = ?")
                .params(p.file().toString(), p.size(), p.sha256(), p.transportFileId(), p.uploaded(), p.transferId(),
                        p.index())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Paquet inconnu : " + p.transferId() + " #" + p.index());
        }
    }

    @Override
    public List<TransferPart> parts(UUID transferId) {
        return jdbc.sql("SELECT * FROM transfer_part WHERE transfer_id = ? ORDER BY part_index").param(transferId)
                .query(JdbcTransferRepository::part).list();
    }

    @Override
    public Optional<TransferPart> findPartByTransportFileId(long transportFileId) {
        return jdbc.sql("SELECT * FROM transfer_part WHERE transport_file_id = ?").param(transportFileId)
                .query(JdbcTransferRepository::part).optional();
    }

    @Override
    public void saveInstances(UUID transferId, Map<String, String> sha256ByInstance) {
        tx.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM transfer_instance WHERE transfer_id = ?").param(transferId).update();
            sha256ByInstance.forEach((uid, sha256) ->
                    jdbc.sql("INSERT INTO transfer_instance (transfer_id, sop_instance_uid, sha256) VALUES (?, ?, ?)")
                            .params(Arrays.asList(transferId, uid, sha256)).update());
        });
    }

    @Override
    public Map<String, String> instances(UUID transferId) {
        Map<String, String> instances = new HashMap<>();
        jdbc.sql("SELECT sop_instance_uid, sha256 FROM transfer_instance WHERE transfer_id = ?").param(transferId)
                .query((ResultSet rs) -> {
                    instances.put(rs.getString("sop_instance_uid"), rs.getString("sha256"));
                });
        return instances;
    }

    @Override
    public List<Transfer> findByStudy(String studyInstanceUid, String calledAet, String destination) {
        return jdbc.sql("SELECT * FROM transfer WHERE study_uid = ? AND called_aet = ? "
                        + "AND destination = ? ORDER BY created_at DESC")
                .params(studyInstanceUid, calledAet, destination)
                .query(JdbcTransferRepository::transfer).list();
    }

    @Override
    public List<Transfer> findFinishedBefore(Instant before, int limit) {
        return jdbc.sql("SELECT * FROM transfer t WHERE state IN ('ACKNOWLEDGED', 'FAILED') AND updated_at < :before "
                        + "AND NOT EXISTS (SELECT 1 FROM transfer o WHERE o.study_uid = t.study_uid "
                        + "AND o.called_aet = t.called_aet AND o.destination = t.destination "
                        + "AND o.created_at < t.created_at AND o.updated_at >= :before AND o.state <> 'ACKNOWLEDGED') "
                        + "ORDER BY updated_at LIMIT :limit")
                .param("before", Sql.utc(before)).param("limit", limit)
                .query(JdbcTransferRepository::transfer).list();
    }

    @Override
    public void delete(List<UUID> transferIds) {
        // Paquets et instances suivent (ON DELETE CASCADE).
        tx.executeWithoutResult(status -> transferIds.forEach(id ->
                jdbc.sql("DELETE FROM transfer WHERE id = ?").param(id).update()));
    }

    private static Transfer transfer(ResultSet rs, int row) throws SQLException {
        return new Transfer(rs.getObject("id", UUID.class), rs.getString("study_uid"), rs.getString("called_aet"),
                rs.getString("destination"), TransferState.valueOf(rs.getString("state")), rs.getLong("size_bytes"),
                rs.getString("package_group_id"), rs.getInt("part_count"), rs.getString("error_message"),
                Sql.instant(rs, "created_at"), Sql.instant(rs, "updated_at"));
    }

    private static TransferPart part(ResultSet rs, int row) throws SQLException {
        return new TransferPart(rs.getObject("transfer_id", UUID.class), rs.getInt("part_index"),
                rs.getInt("part_count"), Path.of(rs.getString("file_path")), rs.getLong("size_bytes"),
                rs.getString("sha256"), rs.getObject("transport_file_id", Long.class), rs.getBoolean("uploaded"));
    }
}
