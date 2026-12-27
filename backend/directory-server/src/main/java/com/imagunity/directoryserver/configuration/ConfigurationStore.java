package com.imagunity.directoryserver.configuration;

import static com.imagunity.directoryserver.common.Times.instant;
import static com.imagunity.directoryserver.common.Times.utc;

import com.imagunity.crypto.SignedDocument;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.LauncherState;
import com.imagunity.directory.SoftwareState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Documents de configuration publiés et derniers comptes rendus des box. */
@Repository
public class ConfigurationStore {

    private final JdbcClient jdbc;

    public ConfigurationStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    public OptionalLong highestSequence() {
        long highest = jdbc.sql("SELECT COALESCE(MAX(sequence), 0) FROM configuration_document").query(Long.class)
                .single();
        return highest == 0 ? OptionalLong.empty() : OptionalLong.of(highest);
    }

    Optional<SignedDocument> find(long sequence) {
        return jdbc.sql("SELECT document FROM configuration_document WHERE sequence = ?").param(sequence)
                .query(String.class).optional().map(SignedDocument::fromJson);
    }

    void save(long sequence, SignedDocument document, Instant issuedAt, Instant publishedAt) {
        jdbc.sql("INSERT INTO configuration_document (sequence, document, issued_at, published_at) VALUES (?, ?, ?, ?)")
                .params(sequence, document.toJson(), utc(issuedAt), utc(publishedAt)).update();
    }

    /** Documents publiés, du plus ancien au plus récent. */
    List<SignedDocument> all() {
        return jdbc.sql("SELECT document FROM configuration_document ORDER BY sequence").query(String.class).list()
                .stream().map(SignedDocument::fromJson).toList();
    }

    /** Enregistre un compte rendu et son document signé, s'il est plus récent que le dernier reçu de cette box. */
    boolean saveReport(ConfigurationReport report, SignedDocument document, Instant receivedAt) {
        Optional<OffsetDateTime> last = jdbc.sql("SELECT reported_at FROM configuration_report WHERE box_id = ?")
                .param(report.boxId()).query(OffsetDateTime.class).optional();
        if (last.isPresent() && !report.reportedAt().isAfter(last.get().toInstant())) {
            return false;
        }
        SoftwareState software = report.software();
        LauncherState launcher = software == null ? null : software.launcher();
        jdbc.sql("DELETE FROM configuration_report WHERE box_id = ?").param(report.boxId()).update();
        jdbc.sql("INSERT INTO configuration_report (box_id, applied, applied_at, refused, refusal, reported_at, "
                        + "received_at, document, software_version, software_sequence, rejected_version, "
                        + "rejected_sequence, launcher_version, launcher_sequence, launcher_rejected_version, "
                        + "launcher_rejected_sequence, launcher_base, server_read_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(report.boxId(), report.applied(), report.appliedAt() == null ? null : utc(report.appliedAt()),
                        report.refused(), report.refusal(), utc(report.reportedAt()), utc(receivedAt),
                        document == null ? null : document.toJson(), software == null ? null : software.version(),
                        software == null ? null : software.sequence(),
                        software == null ? null : software.rejectedVersion(),
                        software == null ? null : software.rejectedSequence(),
                        launcher == null ? null : launcher.version(), launcher == null ? null : launcher.sequence(),
                        launcher == null ? null : launcher.rejectedVersion(),
                        launcher == null ? null : launcher.rejectedSequence(),
                        launcher == null ? null : launcher.base(),
                        launcher == null || launcher.serverReadAt() == null ? null : utc(launcher.serverReadAt()))
                .update();
        return true;
    }

    /** Dernier compte rendu signé de cette box, s'il a été gardé. */
    Optional<SignedDocument> reportDocument(UUID boxId) {
        return jdbc.sql("SELECT document FROM configuration_report WHERE box_id = ? AND document IS NOT NULL")
                .param(boxId).query(String.class).optional().map(SignedDocument::fromJson);
    }

    /** Dernier compte rendu de chaque box. */
    List<Report> reports() {
        return jdbc.sql("SELECT box_id, applied, applied_at, refused, refusal, reported_at, software_version, "
                        + "software_sequence, rejected_version, rejected_sequence, launcher_version, launcher_sequence, "
                        + "launcher_rejected_version, launcher_rejected_sequence, launcher_base, server_read_at "
                        + "FROM configuration_report")
                .query((rs, n) -> new Report(rs.getObject("box_id", UUID.class), rs.getLong("applied"),
                        instant(rs.getObject("applied_at", OffsetDateTime.class)), rs.getLong("refused"),
                        rs.getString("refusal"), instant(rs.getObject("reported_at", OffsetDateTime.class)),
                        rs.getString("software_version") == null ? null : new SoftwareState(
                                rs.getString("software_version"), rs.getLong("software_sequence"),
                                rs.getString("rejected_version"), rs.getLong("rejected_sequence"), launcher(rs))))
                .list();
    }

    private static LauncherState launcher(ResultSet rs) throws SQLException {
        return rs.getString("launcher_version") == null ? null : new LauncherState(rs.getString("launcher_version"),
                rs.getLong("launcher_sequence"), rs.getString("launcher_rejected_version"),
                rs.getLong("launcher_rejected_sequence"), rs.getInt("launcher_base"),
                instant(rs.getObject("server_read_at", OffsetDateTime.class)));
    }

    /** Compte rendu enregistré ; {@code software} est {@code null} pour une box antérieure. */
    record Report(UUID boxId, long applied, Instant appliedAt, long refused, String refusal, Instant reportedAt,
                  SoftwareState software) {
    }
}
