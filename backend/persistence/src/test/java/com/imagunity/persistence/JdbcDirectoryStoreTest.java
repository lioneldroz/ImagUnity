package com.imagunity.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.HybridSignature;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.peer.Peer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class JdbcDirectoryStoreTest {

    private final DataSource dataSource = TestDatabase.migrated();
    private final JdbcDirectoryStore store = new JdbcDirectoryStore(dataSource);
    private final Instant now = Instant.parse("2026-11-12T10:00:00Z");

    @Test
    void remembersTheHighestSerialOfEachBox() {
        UUID box = UUID.randomUUID();

        assertThat(store.highest(box)).isEmpty();
        store.record(box, 2);
        store.record(box, 1);
        store.record(box, 3);

        assertThat(store.highest(box)).hasValue(3);
        assertThat(store.highest(UUID.randomUUID())).isEmpty();
    }

    @Test
    void remembersTheDigestOfTheHighestEntry() {
        UUID box = UUID.randomUUID();
        store.record(box, 2);
        assertThat(store.digest(box)).as("numéro retenu avant l'empreinte").isEmpty();
        store.record(box, 2, "d2");
        store.record(box, 2, "autre");
        assertThat(store.digest(box)).hasValue("d2");
        store.record(box, 1, "d1");
        assertThat(store.digest(box)).hasValue("d2");
        store.record(box, 3, "d3");
        assertThat(store.highest(box)).hasValue(3);
        assertThat(store.digest(box)).hasValue("d3");
        UUID fresh = UUID.randomUUID();
        store.record(fresh, 1, "f1");
        assertThat(store.digest(fresh)).hasValue("f1");
    }

    @Test
    void cachesOneEntryPerBox() {
        UUID box = UUID.randomUUID();
        SignedDocument first = new SignedDocument("{\"serial\":1}", new HybridSignature("IU1", "a", "b"));
        SignedDocument second = new SignedDocument("{\"serial\":2}", HybridKeyPair.generate().sign(new byte[] {1}));

        store.save(box, 1, first, now);
        store.save(box, 2, second, now.plusSeconds(60));

        assertThat(store.entries()).containsExactly(second);
    }

    @Test
    void peerKeepsItsDirectoryBox() {
        JdbcPeerRepository peers = new JdbcPeerRepository(dataSource);
        UUID box = UUID.randomUUID();

        peers.save(new Peer("box-b", 5, "box-b", now).boundTo(box));
        peers.save(new Peer("box-c", 6, "box-c", now));

        assertThat(peers.findByName("box-b")).hasValueSatisfying(p -> assertThat(p.boxId()).isEqualTo(box));
        assertThat(peers.findByName("box-c")).hasValueSatisfying(p -> assertThat(p.boxId()).isNull());
        peers.delete("box-c");
        assertThat(peers.findByName("box-c")).isEmpty();
    }

    @Test
    void anUnreadableDocumentDoesNotHideTheOthers() {
        SignedDocument readable = new SignedDocument("{\"serial\":1}", new HybridSignature("IU1", "a", "b"));
        store.save(UUID.randomUUID(), 1, readable, now);
        JdbcClient.create(dataSource)
                .sql("INSERT INTO directory_entry (box_id, serial, document, fetched_at) VALUES (?, 1, 'abîmé', ?)")
                .params(UUID.randomUUID(), now.atOffset(ZoneOffset.UTC)).update();

        assertThat(store.entries()).containsExactly(readable);
    }

    @Test
    void aHigherSerialWithoutDigestForgetsTheDigestOfThePreviousOne() {
        UUID box = UUID.randomUUID();
        store.record(box, 1, "d1");

        store.record(box, 2);
        assertThat(store.digest(box)).as("empreinte du n° 1").isEmpty();

        store.record(box, 2, "d2");
        store.record(box, 1);
        store.record(box, 2);
        assertThat(store.highest(box)).hasValue(2);
        assertThat(store.digest(box)).hasValue("d2");
    }
}
