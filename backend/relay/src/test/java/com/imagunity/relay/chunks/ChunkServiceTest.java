package com.imagunity.relay.chunks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.imagunity.protocol.ChunkLayout;
import com.imagunity.protocol.Codec;
import com.imagunity.relay.RelayProperties;
import com.imagunity.relay.common.RelayException;
import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.util.unit.DataSize;

/** Règles des morceaux, sur un stockage simulé dont l'espace et les pannes sont réglables. Données synthétiques. */
class ChunkServiceTest {

    private static final int SIZE = 256 * ChunkLayout.KIB;
    private static final DataSize MIN_FREE = DataSize.ofMegabytes(1);

    private static final class FakeContents implements ChunkContents {

        private final Set<String> stored = new HashSet<>();
        private long free = Long.MAX_VALUE;
        private boolean down;

        @Override
        public void commit(IncomingChunks.Received received, String senderId) {
            stored.add(senderId);
        }

        @Override
        public boolean holds(String senderId, long size) {
            return stored.contains(senderId);
        }

        @Override
        public Resource open(String senderId, long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(String senderId) throws IOException {
            if (down) {
                throw new IOException("stockage en panne");
            }
            stored.remove(senderId);
        }

        @Override
        public OptionalLong usableSpace() {
            return OptionalLong.of(free);
        }
    }

    private final FakeContents contents = new FakeContents();
    private ChunkStore store;
    private ChunkService chunks;
    private String key;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:morceaux-" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).load().migrate();
        store = new ChunkStore(dataSource);
        chunks = new ChunkService(store, contents, new RelayProperties(Path.of("inutile"), Duration.ofHours(72),
                Duration.ofDays(7), Duration.ofHours(24), Duration.ofSeconds(1), DataSize.ofGigabytes(1), MIN_FREE, 4,
                null, null, null), Clock.systemUTC());
        key = Codec.base64Url(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded());
    }

    private ChunkService.Created create(UUID box) throws IOException {
        return chunks.create(box, new ChunkService.CreateRequest("IU1", SIZE, "0".repeat(64), key, List.of(key), null));
    }

    private boolean accepted() throws IOException {
        try {
            create(UUID.randomUUID());
            return true;
        } catch (RelayException e) {
            assertThat(e.status().value()).isEqualTo(507);
            return false;
        }
    }

    @Test
    void announcedChunksKeepTheirPlaceOnTheDisk() throws Exception {
        contents.free = MIN_FREE.toBytes() + 2L * SIZE;
        String first = create(UUID.randomUUID()).senderId();
        assertThat(accepted()).isTrue();
        assertThat(accepted()).as("la place des deux premiers est réservée").isFalse();

        store.markUploaded(first); // reçu : il occupe désormais le disque
        contents.free -= SIZE;
        assertThat(accepted()).as("compté une seule fois").isFalse();
        contents.free += SIZE;
        assertThat(accepted()).isTrue();
    }

    @Test
    void simultaneousCreationsDoNotShareTheSamePlace() throws Exception {
        contents.free = MIN_FREE.toBytes() + SIZE;
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 40; i++) {
                executor.submit(() -> {
                    start.await();
                    return accepted() ? accepted.incrementAndGet() : 0;
                });
            }
            start.countDown();
        }
        assertThat(accepted).hasValue(1);
    }

    @Test
    void aChunkAcknowledgedDuringAStorageFailureIsPurgedLater() throws Exception {
        UUID box = UUID.randomUUID();
        ChunkService.Created created = create(box);
        ChunkService.Created pending = create(box);
        for (String senderId : List.of(created.senderId(), pending.senderId())) {
            contents.commit(null, senderId);
            store.markUploaded(senderId);
        }
        contents.down = true;
        assertThatCode(() -> chunks.ack(chunks.recipient(created.recipientIds().getFirst())))
                .as("acquittement enregistré").doesNotThrowAnyException();
        assertThat(chunks.purge()).as("stockage toujours en panne").isZero();

        contents.down = false;
        assertThat(chunks.purge()).isEqualTo(1);
        assertThat(contents.stored).as("l'autre morceau attend toujours son destinataire")
                .containsExactly(pending.senderId());
        assertThat(store.bytesOf(box)).isEqualTo(SIZE);
    }
}
