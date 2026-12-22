package com.imagunity.directoryserver.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.TestDatabase;
import com.imagunity.directoryserver.entries.EntryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Repérage des changements : chaque publication réveille les box, dans quelque ordre qu'elles soient validées. */
class DirectoryEventsTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final DataSource database = TestDatabase.create();
    private final List<String> sent = new ArrayList<>();
    private final DirectoryEvents events = new DirectoryEvents(database, 10) {
        @Override
        void send(String name, String data) {
            sent.add(name + ":" + data);
        }
    };

    private List<String> poll() {
        sent.clear();
        events.poll();
        return List.copyOf(sent);
    }

    @Test
    void aPublicationDatedBeforeTheLastOneSeenIsStillSignalled() {
        Organization organization = new Organization("chu-exemple", HybridKeyPair.generate());
        EntryStore entries = new EntryStore(database);
        publish(organization, entries, NOW);
        assertThat(poll()).as("état initial").isEmpty();

        // Datée, puis retenue par le verrou des publications : visible après une publication datée plus tard.
        publish(organization, entries, NOW.plusSeconds(2));
        assertThat(poll()).containsExactly("publication:entrees");
        publish(organization, entries, NOW.plusSeconds(1));
        assertThat(poll()).containsExactly("publication:entrees");
        assertThat(poll()).isEmpty();
    }

    private static void publish(Organization organization, EntryStore entries, Instant at) {
        SignedDocument document = organization.enroll(EnrollmentRequest.create(HybridKeyPair.generate(),
                UUID.randomUUID(), "Box", Map.of(), NOW), NOW, Duration.ofDays(30), 1);
        entries.save(new EntryVerifier(organization.id(), organization.publicKey(), SerialMemory.inMemory(),
                Clock.fixed(NOW, ZoneOffset.UTC)).verify(document).entry(), document, at);
    }

    @Test
    void crossedConfigurationsAndRecognitionsAreSignalled() {
        JdbcClient jdbc = JdbcClient.create(database);
        poll();
        for (int seconds : new int[] {2, 1}) {
            jdbc.sql("INSERT INTO configuration_document (sequence, document, issued_at, published_at) VALUES (?, '', "
                    + "?, ?)").params(seconds, at(seconds), at(seconds)).update();
            jdbc.sql("INSERT INTO recognition (partner_fingerprint, serial, partner_organization, revoked, valid_until, "
                    + "document, published_at) VALUES ('p', ?, 'p', FALSE, ?, '', ?)")
                    .params(seconds, at(seconds), at(seconds)).update();
            assertThat(poll()).containsExactly("publication:configurations", "publication:reconnaissances");
        }
        assertThat(poll()).isEmpty();
    }

    private static java.time.OffsetDateTime at(int seconds) {
        return NOW.plusSeconds(seconds).atOffset(ZoneOffset.UTC);
    }

    @Test
    void crossedTestRequestsAreSignalledOnceEach() {
        SignedDocument document = new Organization("chu-exemple", HybridKeyPair.generate())
                .signTestRequest(UUID.randomUUID(), NOW);
        TestRequestStore requests = new TestRequestStore(database);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        requests.save(UUID.randomUUID(), document, NOW, NOW);
        assertThat(poll()).as("état initial").isEmpty();

        requests.save(second, document, NOW, NOW.plusSeconds(2));
        assertThat(poll()).containsExactly("essai:" + second);
        requests.save(first, document, NOW, NOW.plusSeconds(1));
        assertThat(poll()).containsExactly("essai:" + first);
        requests.save(second, document, NOW, NOW.plusSeconds(3));
        assertThat(poll()).as("nouvelle demande de la même box").containsExactly("essai:" + second);
        requests.save(first, document, NOW, NOW.plusSeconds(600));
        assertThat(poll()).containsExactly("essai:" + first);
        assertThat(poll()).isEmpty();
    }
}
