package com.imagunity.directoryserver.federation;

import static com.imagunity.directoryserver.common.Times.utc;

import com.imagunity.directory.Freshness;
import com.imagunity.directory.SignedDocument;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Entrées et preuves de fraîcheur relayées des partenaires, désignés par l'empreinte de leur clé. */
@Repository
public class PartnerStore {

    private final JdbcClient jdbc;

    public PartnerStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    /** Retient la preuve de fraîcheur relayée d'un partenaire, si elle est plus récente que la précédente. */
    void saveFreshness(String partner, Freshness freshness, Instant issuedAt, Instant fetchedAt) {
        Optional<OffsetDateTime> stored = jdbc
                .sql("SELECT issued_at FROM partner_freshness WHERE partner_fingerprint = ?").param(partner).query(OffsetDateTime.class).optional();
        if (stored.isEmpty()) {
            jdbc.sql("INSERT INTO partner_freshness (partner_fingerprint, freshness, issued_at, fetched_at) "
                    + "VALUES (?, ?, ?, ?)").params(partner, freshness.toJson(), utc(issuedAt), utc(fetchedAt)).update();
        } else if (stored.get().toInstant().isBefore(issuedAt)) {
            jdbc.sql("UPDATE partner_freshness SET freshness = ?, issued_at = ?, fetched_at = ? WHERE "
                    + "partner_fingerprint = ?").params(freshness.toJson(), utc(issuedAt), utc(fetchedAt), partner)
                    .update();
        }
    }

    Optional<Freshness> freshness(String partner) {
        return jdbc.sql("SELECT freshness FROM partner_freshness WHERE partner_fingerprint = ?").param(partner)
                .query(String.class).optional().map(Freshness::fromJson);
    }

    /** Retient l'entrée relayée d'une box de partenaire, si elle est plus récente que celle déjà gardée. */
    boolean saveEntry(String partner, UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
        Optional<Long> stored = jdbc
                .sql("SELECT serial FROM partner_entry WHERE partner_fingerprint = ? AND box_id = ?").params(partner, boxId).query(Long.class).optional();
        if (stored.isEmpty()) {
            jdbc.sql("INSERT INTO partner_entry (partner_fingerprint, box_id, serial, document, fetched_at, seq) "
                            + "VALUES (?, ?, ?, ?, ?, nextval('directory_seq'))")
                    .params(partner, boxId, serial, document.toJson(), utc(fetchedAt)).update();
            return true;
        }
        if (serial <= stored.get()) {
            return false;
        }
        jdbc.sql("UPDATE partner_entry SET serial = ?, document = ?, fetched_at = ?, seq = nextval('directory_seq') "
                + "WHERE partner_fingerprint = ? "
                + "AND box_id = ?").params(serial, document.toJson(), utc(fetchedAt), partner, boxId).update();
        return true;
    }

    /** Curseur courant des entrées relayées d'un partenaire (0 sans entrée). */
    long cursor(String partner) {
        return jdbc.sql("SELECT COALESCE(MAX(seq), 0) FROM partner_entry WHERE partner_fingerprint = ?")
                .param(partner).query(Long.class).single();
    }

    /** Entrées relayées d'un partenaire. */
    List<SignedDocument> entries(String partner) {
        return entriesSince(partner, 0);
    }

    /** Entrées relayées d'un partenaire, reçues ou changées après le curseur {@code since}. */
    List<SignedDocument> entriesSince(String partner, long since) {
        return jdbc.sql("SELECT document FROM partner_entry WHERE partner_fingerprint = ? AND seq > ? ORDER BY box_id")
                .params(partner, since).query(String.class).list().stream().map(SignedDocument::fromJson).toList();
    }
}
