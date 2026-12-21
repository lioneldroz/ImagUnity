package com.imagunity.domain.peer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Méthode par défaut du dépôt des partenaires. */
class PeerRepositoryTest {

    @Test
    void findByBoxIdSearchesTheListByDefault() {
        UUID box = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-21T12:00:00Z");
        List<Peer> all = List.of(new Peer("box-b", 5, null, now).boundTo(box), new Peer("box-c", 6, null, now),
                new Peer("box-d", 7, null, now).boundTo(box));
        PeerRepository repository = new PeerRepository() {
            @Override
            public void save(Peer peer) {
            }

            @Override
            public Optional<Peer> findByName(String name) {
                return Optional.empty();
            }

            @Override
            public Optional<Peer> findByTransportPeerId(long transportPeerId) {
                return Optional.empty();
            }

            @Override
            public List<Peer> findAll() {
                return all;
            }

            @Override
            public void delete(String name) {
            }
        };

        assertThat(repository.findByBoxId(box)).map(Peer::name).as("le premier par nom").contains("box-b");
        assertThat(repository.findByBoxId(UUID.randomUUID())).isEmpty();
    }
}
