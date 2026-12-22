package com.imagunity.directoryserver.federation;

import static com.imagunity.directoryserver.common.Times.utc;

import com.imagunity.directory.Freshness;
import com.imagunity.directory.SignedDocument;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntSupplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Entrées et preuves de fraîcheur relayées des partenaires, désignés par l'empreinte de leur clé. */
@Repository
public class PartnerStore {

    private final JdbcClient jdbc;

    public PartnerStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    /** Retient la preuve de fraîcheur relayée d'un partenaire, si elle est plus récente que la précédente. */
    void saveFreshness(String partner, Freshness freshness, Instant issuedAt, Instant fetchedAt) {
        insertOrUpdate("SELECT COUNT(*) FROM partner_freshness WHERE partner_fingerprint = ?", List.of(partner),
                () -> jdbc.sql("INSERT INTO partner_freshness (partner_fingerprint, freshness, issued_at, fetched_at) "
                                + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                        .params(partner, freshness.toJson(), utc(issuedAt), utc(fetchedAt)).update(),
                () -> jdbc.sql("UPDATE partner_freshness SET freshness = ?, issued_at = ?, fetched_at = ? "
                                + "WHERE partner_fingerprint = ? AND issued_at < ?")
                        .params(freshness.toJson(), utc(issuedAt), utc(fetchedAt), partner, utc(issuedAt)).update());
    }

    /**
     * Ajoute une ligne, ou la remplace si elle existe. Une autre instance du service peut l'ajouter ou la changer entre
     * les deux : l'ajout ne fait alors rien, et la mise à jour porte elle-même la condition « plus récente ».
     *
     * @return vrai si la ligne a été écrite
     */
    private boolean insertOrUpdate(String count, List<?> key, IntSupplier insert, IntSupplier update) {
        boolean absent = jdbc.sql(count).params(key).query(Integer.class).single() == 0;
        return absent && insert.getAsInt() > 0 || update.getAsInt() > 0;
    }

    Optional<Freshness> freshness(String partner) {
        return jdbc.sql("SELECT freshness FROM partner_freshness WHERE partner_fingerprint = ?").param(partner)
                .query(String.class).optional().map(Freshness::fromJson);
    }

    /**
     * Retient l'entrée relayée d'une box de partenaire, si elle est plus récente que celle déjà gardée. Comme pour les entrées de
     * l'organisation, le verrou des publications est pris avant de tirer le numéro d'ordre : les numéros deviennent
     * visibles dans l'ordre (voir {@code V9__verrou_publication}).
     *
     * @return vrai si elle a été retenue
     */
    @Transactional
    public boolean saveEntry(String partner, UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
        jdbc.sql("SELECT id FROM publication_lock WHERE id = 1 FOR UPDATE").query(Integer.class).single();
        return insertOrUpdate("SELECT COUNT(*) FROM partner_entry WHERE partner_fingerprint = ? AND box_id = ?",
                List.of(partner, boxId),
                () -> jdbc.sql("INSERT INTO partner_entry (partner_fingerprint, box_id, serial, document, fetched_at, "
                                + "seq) VALUES (?, ?, ?, ?, ?, nextval('directory_seq')) ON CONFLICT DO NOTHING")
                        .params(partner, boxId, serial, document.toJson(), utc(fetchedAt)).update(),
                () -> jdbc.sql("UPDATE partner_entry SET serial = ?, document = ?, fetched_at = ?, "
                                + "seq = nextval('directory_seq') WHERE partner_fingerprint = ? AND box_id = ? "
                                + "AND serial < ?")
                        .params(serial, document.toJson(), utc(fetchedAt), partner, boxId, serial).update());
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
