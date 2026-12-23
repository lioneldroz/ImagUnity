package com.imagunity.persistence;

import com.imagunity.directory.EntryCache;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import java.lang.System.Logger.Level;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Côté box : cache des entrées de l'annuaire déjà vérifiées et mémoire des numéros d'émission vus (refus des
 * retours en arrière), en base, pour survivre aux redémarrages et à un annuaire momentanément injoignable.
 */
public final class JdbcDirectoryStore implements SerialMemory, EntryCache {

    private static final System.Logger LOG = System.getLogger(JdbcDirectoryStore.class.getName());

    private final JdbcClient jdbc;

    public JdbcDirectoryStore(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    @Override
    public OptionalLong highest(UUID boxId) {
        return jdbc.sql("SELECT serial FROM directory_serial WHERE box_id = ?").param(boxId).query(Long.class)
                .optional().map(OptionalLong::of).orElse(OptionalLong.empty());
    }

    @Override
    public Optional<String> digest(UUID boxId) {
        return jdbc.sql("SELECT digest FROM directory_serial WHERE box_id = ?").param(boxId).query(String.class)
                .optional();
    }

    @Override
    public void record(UUID boxId, long serial, String digest) {
        OptionalLong current = highest(boxId);
        if (current.isEmpty() || serial > current.getAsLong()) {
            jdbc.sql("MERGE INTO directory_serial (box_id, serial, digest) KEY (box_id) VALUES (?, ?, ?)")
                    .params(boxId, serial, digest).update();
        } else if (serial == current.getAsLong()) {
            jdbc.sql("UPDATE directory_serial SET digest = ? WHERE box_id = ? AND digest IS NULL")
                    .params(digest, boxId).update();
        }
    }

    @Override
    public void record(UUID boxId, long serial) {
        jdbc.sql("MERGE INTO directory_serial (box_id, serial) KEY (box_id) VALUES (?, "
                        + "GREATEST(?, COALESCE((SELECT serial FROM directory_serial WHERE box_id = ?), 0)))")
                .params(boxId, serial, boxId).update();
    }

    @Override
    public void save(UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
        jdbc.sql("MERGE INTO directory_entry (box_id, serial, document, fetched_at) KEY (box_id) VALUES (?, ?, ?, ?)")
                .params(boxId, serial, document.toJson(), JdbcTransferRepository.utc(fetchedAt)).update();
    }

    @Override
    public List<SignedDocument> entries() {
        return jdbc.sql("SELECT document FROM directory_entry ORDER BY box_id").query(String.class).list().stream()
                .flatMap(json -> readable(json).stream()).toList();
    }

    /** Un document illisible est écarté : l'annuaire le rendra, et les autres suffisent à démarrer sans lui. */
    private static Optional<SignedDocument> readable(String json) {
        try {
            return Optional.of(SignedDocument.fromJson(json));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Document d'annuaire en cache illisible : écarté", e);
            return Optional.empty();
        }
    }
}
