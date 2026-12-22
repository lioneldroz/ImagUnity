package com.imagunity.directoryserver.enrollment;

import static com.imagunity.directoryserver.common.Times.utc;

import com.imagunity.directory.EnrollmentSubmission;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Demandes d'enrôlement en attente, une par box. */
@Repository
public class EnrollmentStore {

    /** Demande en attente. */
    record Pending(UUID boxId, String displayName, String fingerprint, String codeId, String submission,
                   Instant receivedAt) {
    }

    private final JdbcClient jdbc;

    public EnrollmentStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    /** Enregistre la demande de cette box, à la place de la précédente. */
    void save(UUID boxId, String displayName, String fingerprint, EnrollmentSubmission submission, Instant at) {
        jdbc.sql("DELETE FROM enrollment_request WHERE box_id = ?").param(boxId).update();
        jdbc.sql("INSERT INTO enrollment_request (box_id, display_name, fingerprint, code_id, submission, "
                        + "received_at) VALUES (?, ?, ?, ?, ?, ?)")
                .params(boxId, displayName, fingerprint, submission.code(), submission.toJson(),
                        utc(at)).update();
    }

    /** Vrai si le responsable a refusé la demande de cette box. */
    boolean refused(UUID boxId) {
        return jdbc.sql("SELECT COUNT(*) FROM enrollment_request WHERE box_id = ? AND refused_at IS NOT NULL")
                .param(boxId).query(Integer.class).single() > 0;
    }

    /** Refuse la demande de cette box : elle n'est plus listée, et son contenu est effacé ; faux s'il n'y en avait pas. */
    boolean refuse(UUID boxId, Instant at) {
        return jdbc.sql("UPDATE enrollment_request SET refused_at = ?, submission = '' WHERE box_id = ? "
                        + "AND refused_at IS NULL")
                .params(utc(at), boxId).update() > 0;
    }

    boolean exists(UUID boxId) {
        return jdbc.sql("SELECT COUNT(*) FROM enrollment_request WHERE box_id = ?").param(boxId)
                .query(Integer.class).single() > 0;
    }

    /** Nombre de demandes en attente, sans celles que le responsable a refusées. */
    int pending() {
        return jdbc.sql("SELECT COUNT(*) FROM enrollment_request WHERE refused_at IS NULL").query(Integer.class).single();
    }

    /** Demandes en attente, de la plus récente à la plus ancienne. */
    List<Pending> all() {
        return jdbc.sql("SELECT * FROM enrollment_request WHERE refused_at IS NULL ORDER BY received_at DESC")
                .query((rs, n) -> new Pending(rs.getObject("box_id", UUID.class), rs.getString("display_name"),
                        rs.getString("fingerprint"), rs.getString("code_id"), rs.getString("submission"),
                        rs.getObject("received_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    public void delete(UUID boxId) {
        jdbc.sql("DELETE FROM enrollment_request WHERE box_id = ?").param(boxId).update();
    }

    /** Efface les demandes en attente reçues avant {@code pending}, et les refus antérieurs à {@code refused}. */
    int purgeBefore(Instant pending, Instant refused) {
        return jdbc.sql("DELETE FROM enrollment_request WHERE (refused_at IS NULL AND received_at < ?) "
                        + "OR refused_at < ?")
                .params(utc(pending), utc(refused)).update();
    }
}
