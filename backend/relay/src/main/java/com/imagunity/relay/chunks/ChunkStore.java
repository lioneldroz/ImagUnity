package com.imagunity.relay.chunks;

import static com.imagunity.relay.common.Times.instant;
import static com.imagunity.relay.common.Times.utc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Métadonnées des morceaux et de leurs destinataires (le contenu est à part, {@link ChunkContents}). */
public final class ChunkStore {

    /**
     * Un morceau.
     *
     * @param senderId  identifiant de l'émetteur (capacité)
     * @param boxId     box déposante
     * @param senderKey clé publique Ed25519 de l'émetteur (X.509, base64url)
     * @param size      taille attendue
     * @param digest    empreinte SHA-256 attendue
     * @param uploaded  vrai une fois le contenu reçu et vérifié
     * @param createdAt création
     * @param expiresAt expiration
     */
    public record Chunk(String senderId, UUID boxId, String senderKey, int size, String digest, boolean uploaded,
                        Instant createdAt, Instant expiresAt) {
    }

    /**
     * Un destinataire d'un morceau.
     *
     * @param recipientId  identifiant de retrait (capacité)
     * @param senderId     morceau
     * @param recipientKey clé publique Ed25519 de retrait (X.509, base64url)
     * @param acked        vrai une fois acquitté (accès révoqué)
     */
    public record Recipient(String recipientId, String senderId, String recipientKey, boolean acked) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    public ChunkStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Enregistre un morceau et ses destinataires d'un seul tenant : si une insertion échoue, rien ne reste (sinon un
     * morceau orphelin, dont la box ne connaît pas l'identifiant, compterait dans son quota jusqu'à la purge).
     */
    public void create(Chunk chunk, List<Recipient> recipients) {
        transactions.executeWithoutResult(status -> insert(chunk, recipients));
    }

    private void insert(Chunk chunk, List<Recipient> recipients) {
        jdbc.sql("INSERT INTO chunk (sender_id, box_id, sender_key, size, digest, uploaded, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(chunk.senderId(), chunk.boxId(), chunk.senderKey(), chunk.size(), chunk.digest(),
                        chunk.uploaded(), utc(chunk.createdAt()), utc(chunk.expiresAt()))
                .update();
        for (Recipient r : recipients) {
            jdbc.sql("INSERT INTO chunk_recipient (recipient_id, sender_id, recipient_key, acked) VALUES (?, ?, ?, ?)")
                    .params(r.recipientId(), r.senderId(), r.recipientKey(), r.acked()).update();
        }
    }

    public Optional<Chunk> chunk(String senderId) {
        return jdbc.sql("SELECT * FROM chunk WHERE sender_id = ?").param(senderId).query(ChunkStore::chunk)
                .optional();
    }

    public Optional<Recipient> recipient(String recipientId) {
        return jdbc.sql("SELECT * FROM chunk_recipient WHERE recipient_id = ?").param(recipientId)
                .query(ChunkStore::recipient).optional();
    }

    public List<Recipient> recipients(String senderId) {
        return jdbc.sql("SELECT * FROM chunk_recipient WHERE sender_id = ? ORDER BY recipient_id").param(senderId)
                .query(ChunkStore::recipient).list();
    }

    /** Marque le morceau téléversé ; faux s'il n'existe plus (supprimé pendant le téléversement). */
    public boolean markUploaded(String senderId) {
        return jdbc.sql("UPDATE chunk SET uploaded = TRUE WHERE sender_id = ?").param(senderId).update() == 1;
    }

    public void ack(String recipientId) {
        jdbc.sql("UPDATE chunk_recipient SET acked = TRUE WHERE recipient_id = ?").param(recipientId).update();
    }

    public void delete(String senderId) {
        transactions.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM chunk_recipient WHERE sender_id = ?").param(senderId).update();
            jdbc.sql("DELETE FROM chunk WHERE sender_id = ?").param(senderId).update();
        });
    }

    /** Volume déposé par une box et encore présent. */
    public long bytesOf(UUID boxId) {
        return jdbc.sql("SELECT COALESCE(SUM(size), 0) FROM chunk WHERE box_id = ?").param(boxId).query(Long.class)
                .single();
    }

    /** Volume annoncé et pas encore reçu, toutes box confondues. */
    public long awaitedBytes() {
        return jdbc.sql("SELECT COALESCE(SUM(size), 0) FROM chunk WHERE uploaded = FALSE").query(Long.class).single();
    }

    /**
     * Morceaux à supprimer : expirés, créés et jamais téléversés depuis {@code incompleteBefore}, ou acquittés par tous
     * leurs destinataires (stockage en panne, ou relais arrêté, au moment du dernier acquittement).
     */
    public List<String> purgeable(Instant now, Instant incompleteBefore) {
        return jdbc.sql("SELECT sender_id FROM chunk c WHERE expires_at < ? OR (uploaded = FALSE AND created_at < ?) "
                        + "OR NOT EXISTS (SELECT 1 FROM chunk_recipient r WHERE r.sender_id = c.sender_id "
                        + "AND r.acked = FALSE)")
                .params(utc(now), utc(incompleteBefore)).query(String.class).list();
    }

    private static Chunk chunk(ResultSet rs, int row) throws SQLException {
        return new Chunk(rs.getString("sender_id"), rs.getObject("box_id", UUID.class), rs.getString("sender_key"),
                rs.getInt("size"), rs.getString("digest"), rs.getBoolean("uploaded"),
                instant(rs, "created_at"),
                instant(rs, "expires_at"));
    }

    private static Recipient recipient(ResultSet rs, int row) throws SQLException {
        return new Recipient(rs.getString("recipient_id"), rs.getString("sender_id"), rs.getString("recipient_key"),
                rs.getBoolean("acked"));
    }
}
