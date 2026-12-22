package com.imagunity.directoryserver.enrollment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.EnrollmentSubmission;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directoryserver.TestDatabase;
import com.imagunity.directoryserver.entries.EntryStore;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Plafond des demandes d'enrôlement en attente. */
class EnrollmentServiceTest {

    private static final Organization ORGANIZATION = new Organization("chu-exemple", HybridKeyPair.generate());

    private static EnrollmentSubmission submission(UUID box) {
        return EnrollmentSubmission.of(EnrollmentRequest.create(HybridKeyPair.generate(), box, "Box", Map.of(),
                Instant.now()), null);
    }

    @Test
    void aRefusedRequestLeavesItsPlaceToAnother() {
        DataSource database = TestDatabase.create();
        EnrollmentStore store = new EnrollmentStore(database);
        Clock clock = Clock.systemUTC();
        EnrollmentService service = new EnrollmentService(store, new PublishedBoxes(new EntryStore(database),
                ORGANIZATION.id(), ORGANIZATION.publicKey(), clock), clock);
        UUID refused = UUID.randomUUID();
        EnrollmentSubmission fake = submission(refused);
        store.save(refused, "Box", "XXXX", fake, clock.instant());
        for (int i = 1; i < EnrollmentService.MAX_PENDING; i++) {
            store.save(UUID.randomUUID(), "Box " + i, "XXXX", fake, clock.instant());
        }
        UUID real = UUID.randomUUID();
        assertThatThrownBy(() -> service.submit(submission(real).toJson()))
                .isInstanceOf(EnrollmentService.TooManyException.class);

        service.refuse(refused);
        service.submit(submission(real).toJson());

        assertThat(service.pending()).hasSize(EnrollmentService.MAX_PENDING)
                .anyMatch(p -> p.boxId().equals(real)).noneMatch(p -> p.boxId().equals(refused));
        assertThatThrownBy(() -> service.submit(fake.toJson())).as("le refus tient toujours")
                .hasMessageContaining("refusée par le responsable");
    }
}
