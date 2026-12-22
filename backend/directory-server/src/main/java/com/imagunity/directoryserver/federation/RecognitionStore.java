package com.imagunity.directoryserver.federation;

import static com.imagunity.directoryserver.common.Times.utc;

import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reconnaissances publiées, historique compris ; la courante est celle de numéro le plus haut pour chaque partenaire.
 */
@Repository
public class RecognitionStore {

    private final JdbcClient jdbc;

    public RecognitionStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    void save(Recognition recognition, SignedDocument document, Instant publishedAt) {
        jdbc.sql("INSERT INTO recognition (partner_fingerprint, serial, partner_organization, revoked, valid_until, "
                        + "document, published_at) VALUES (?, ?, ?, ?, ?, ?, ?)")
                .params(recognition.partner().fingerprint(), recognition.serial(),
                        recognition.partner().organization(), recognition.revoked(), utc(recognition.validUntil()),
                        document.toJson(), utc(publishedAt))
                .update();
    }

    OptionalLong highestSerial(String partner) {
        return jdbc.sql("SELECT serial FROM recognition WHERE partner_fingerprint = ? ORDER BY serial DESC LIMIT 1")
                .param(partner).query(Long.class).optional().map(OptionalLong::of).orElse(OptionalLong.empty());
    }

    Optional<SignedDocument> find(String partner, long serial) {
        return jdbc.sql("SELECT document FROM recognition WHERE partner_fingerprint = ? AND serial = ?")
                .params(partner, serial).query(String.class).optional().map(SignedDocument::fromJson);
    }

    /** Reconnaissance courante de chaque partenaire. */
    List<SignedDocument> current() {
        return jdbc.sql("SELECT r.document FROM recognition r WHERE r.serial = (SELECT MAX(serial) FROM recognition m "
                        + "WHERE m.partner_fingerprint = r.partner_fingerprint) ORDER BY r.partner_organization, "
                        + "r.partner_fingerprint")
                .query(String.class).list().stream().map(SignedDocument::fromJson).toList();
    }

    /** Plus haut numéro publié de chaque reconnaissance, par empreinte du partenaire (preuve de fraîcheur). */
    Map<String, Long> highestSerials() {
        Map<String, Long> serials = new TreeMap<>();
        jdbc.sql("SELECT partner_fingerprint, MAX(serial) AS serial FROM recognition GROUP BY partner_fingerprint")
                .query((rs, n) -> serials.put(rs.getString("partner_fingerprint"), rs.getLong("serial"))).list();
        return serials;
    }
}
