package com.imagunity.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.domain.peer.Peer;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PairingServiceTest {

    /** Horloge réglable. */
    private static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-11-11T12:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final TestClock clock = new TestClock();
    private final InMemoryRepositories.Peers peers = new InMemoryRepositories.Peers();
    private final FakeTransport transport = new FakeTransport();
    private PairingService pairing;

    @BeforeEach
    void setUp() {
        pairing = new PairingService(peers, transport, clock, Duration.ofHours(1));
        pairing.start();
    }

    private static TransportEvent.PeerConnected connected(long id, String displayName) {
        return new TransportEvent.PeerConnected(new PeerId(id), displayName);
    }

    private static final String ADDRESS = "https://relais.example/iu/v1/queues/" + "b".repeat(43);

    @Test
    void theOperatorNamesThePeerItConnectsTo() {
        pairing.join("box-b", ADDRESS, null);

        transport.emit(connected(5, "profil-annonce"));

        assertThat(transport.acceptedLinks).containsExactly(ADDRESS);
        assertThat(pairing.peers()).singleElement().satisfies(p -> {
            assertThat(p.name()).isEqualTo("box-b");
            assertThat(p.transportPeerId()).isEqualTo(5);
            assertThat(p.displayName()).isEqualTo("profil-annonce");
            assertThat(p.pairedAt()).isEqualTo(clock.now);
            assertThat(p.boxId()).as("liée par la poignée de main").isNull();
        });
    }

    @Test
    void incomingConnectionsAreProvisionalUntilTheHandshake() {
        transport.emit(connected(12, "box-a"));

        assertThat(peers.findByName("attente-12")).hasValueSatisfying(p -> assertThat(p.boxId()).isNull());
    }

    @Test
    void pairingExpires() {
        pairing.join("box-b", ADDRESS, null);
        clock.now = clock.now.plus(Duration.ofHours(2));

        transport.emit(connected(5, "box-b"));

        assertThat(pairing.peers()).extracting(Peer::name).containsExactly("attente-5");
    }

    @Test
    void onlyOneConnectionPerPairing() {
        pairing.join("box-b", ADDRESS, null);
        transport.emit(connected(5, "box-b"));

        transport.emit(connected(6, "autre"));

        assertThat(pairing.peers()).extracting(Peer::name).containsExactlyInAnyOrder("attente-6", "box-b");
    }

    @Test
    void alreadyPairedContactIsNotRenamed() {
        pairing.join("box-b", ADDRESS, null);
        transport.emit(connected(5, "box-b"));
        pairing.join("box-c", ADDRESS, null);

        transport.emit(connected(5, "box-b")); // reconnexion d'un contact connu

        assertThat(peers.findByTransportPeerId(5)).map(Peer::name).contains("box-b");
        transport.emit(connected(6, "box-c")); // l'appairage en cours reste disponible
        assertThat(peers.findByName("box-c")).map(Peer::transportPeerId).contains(6L);
    }

    @Test
    void onlyTheExpectedBoxReceivesTheChosenName() {
        UUID expected = UUID.randomUUID();
        transport.authenticated.put(6L, UUID.randomUUID());
        transport.authenticated.put(5L, expected);
        pairing.join("box-b", ADDRESS, expected);

        transport.emit(connected(6, "autre box")); // une autre box se connecte pendant l'appairage

        assertThat(peers.findByName("attente-6")).isPresent();
        transport.emit(connected(5, "box-b"));
        assertThat(peers.findByName("box-b")).map(Peer::transportPeerId).contains(5L);
    }

    @Test
    void aProvisionalContactOfTheExpectedBoxIsRenamed() {
        UUID expected = UUID.randomUUID();
        transport.authenticated.put(7L, expected);
        transport.emit(connected(7, "box-b")); // déjà connue comme contact provisoire
        pairing.join("box-b", ADDRESS, expected);

        transport.emit(connected(7, "box-b"));

        assertThat(pairing.peers()).extracting(Peer::name).containsExactly("box-b");
        transport.authenticated.put(8L, UUID.randomUUID());
        transport.emit(connected(8, "autre"));
        assertThat(peers.findByName("attente-8")).as("appairage consommé").isPresent();
    }

    @Test
    void failedJoinLeavesNoPendingPairing() {
        transport.failAccept = true;

        assertThatThrownBy(() -> pairing.join("box-a", ADDRESS, null)).isInstanceOf(TransportException.class);
        transport.emit(connected(9, "box-a"));

        assertThat(pairing.peers()).extracting(Peer::name).containsExactly("attente-9");
    }

    @Test
    void rejectsInvalidNames() {
        assertThatThrownBy(() -> pairing.join("a b", ADDRESS, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(transport.acceptedLinks).isEmpty();
    }

    @Test
    void otherEventsAreIgnored() {
        pairing.join("box-b", ADDRESS, null);

        transport.emit(new TransportEvent.MessageReceived(new PeerId(5), "x"));

        assertThat(pairing.peers()).isEmpty();
    }

    @Test
    void pairingAgainAnAlreadyNamedPeerEndsThePairing() {
        UUID expected = UUID.randomUUID();
        transport.authenticated.put(5L, expected);
        pairing.join("box-b", ADDRESS, expected);
        transport.emit(connected(5, "b"));
        assertThat(pairing.busy()).isFalse();

        // Pas encore vérifié par la poignée de main : la box n'apparaît pas comme appairée, on redemande.
        pairing.join("box-b-2", ADDRESS, expected);
        transport.emit(connected(5, "b"));

        assertThat(pairing.busy()).as("l'appairage d'une autre box n'est pas bloqué").isFalse();
        assertThat(pairing.peers()).extracting(Peer::name).containsExactly("box-b");
    }

    @Test
    void anotherKnownPeerDoesNotEndThePairing() {
        transport.authenticated.put(5L, UUID.randomUUID());
        peers.save(new Peer("box-c", 5, "c", clock.now));
        pairing.join("box-b", ADDRESS, UUID.randomUUID());

        transport.emit(connected(5, "c"));

        assertThat(pairing.busy()).isTrue();
    }

    @Test
    void aChosenNameIsNeverTakenForAProvisionalOne() {
        pairing.join("attente-nord", ADDRESS, null);
        transport.emit(connected(5, "box-b"));
        pairing.join("box-b", ADDRESS, null);
        transport.emit(connected(5, "box-b")); // reconnexion

        assertThat(pairing.peers()).extracting(Peer::name).as("pas renommé").containsExactly("attente-nord");
        assertThatThrownBy(() -> pairing.join("attente-7", ADDRESS, null)).as("nom que la box donnera au contact n° 7")
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("réservé");
    }

    @Test
    void theNameOfAnotherPartnerIsRefused() {
        UUID boxB = UUID.randomUUID();
        UUID boxC = UUID.randomUUID();
        peers.save(new Peer("site-b", 5, "b", clock.now, boxB));
        transport.authenticated.put(6L, boxC);

        assertThatThrownBy(() -> pairing.join("site-b", ADDRESS, boxC)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("déjà utilisé");
        transport.emit(connected(6, "c"));
        assertThat(peers.findByName("site-b")).map(Peer::boxId).as("partenaire gardé").contains(boxB);

        // Connecté, mais pas encore vérifié par la poignée de main : son nom est déjà à lui.
        UUID boxD = UUID.randomUUID();
        transport.authenticated.put(7L, boxD);
        pairing.join("site-d", ADDRESS, boxD);
        transport.emit(connected(7, "d"));
        assertThatThrownBy(() -> pairing.join("site-d", ADDRESS, boxC)).hasMessageContaining("déjà utilisé");
        pairing.join("site-d", ADDRESS, boxD); // la même box peut être redemandée
    }

    @Test
    void severalBoxesCanBePairedAtTheSameTime() {
        UUID boxB = UUID.randomUUID();
        UUID boxC = UUID.randomUUID();
        transport.authenticated.put(5L, boxB);
        transport.authenticated.put(6L, boxC);
        pairing.join("site-b", ADDRESS, boxB);
        assertThatThrownBy(() -> pairing.join("site-b", ADDRESS, boxC)).as("nom réservé par la première demande")
                .hasMessageContaining("déjà utilisé");
        pairing.join("site-c", ADDRESS, boxC);

        transport.emit(connected(5, "b"));
        assertThat(pairing.busy()).as("l'autre demande attend toujours").isTrue();
        transport.emit(connected(6, "c"));

        assertThat(peers.findByName("site-b")).map(Peer::transportPeerId).contains(5L);
        assertThat(peers.findByName("site-c")).map(Peer::transportPeerId).contains(6L);
        assertThat(pairing.busy()).isFalse();
    }
}
