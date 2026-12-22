package com.imagunity.directoryserver.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.TestDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Deux instances du service lisent le même annuaire de partenaire et gardent ses entrées dans la même base. */
class PartnerStoreTest {

    @Test
    void theNewestEntryStaysWhenTwoInstancesSaveTheSameBox() throws Exception {
        PartnerStore store = new PartnerStore(TestDatabase.create());
        Organization partner = new Organization("partenaire", HybridKeyPair.generate());
        SignedDocument older = document(partner, 1);
        SignedDocument newer = document(partner, 2);
        CyclicBarrier together = new CyclicBarrier(2);
        try (ExecutorService instances = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 300; i++) {
                UUID box = UUID.randomUUID();
                String fingerprint = "partenaire-" + i;
                Future<Boolean> first = instances.submit(() -> {
                    together.await();
                    return store.saveEntry(fingerprint, box, 1, older, Instant.now());
                });
                Future<Boolean> second = instances.submit(() -> {
                    together.await();
                    return store.saveEntry(fingerprint, box, 2, newer, Instant.now());
                });
                first.get();
                assertThat(second.get()).as("tour " + i).isTrue();
                assertThat(store.entries(fingerprint)).as("tour " + i).containsExactly(newer);
            }
        }
    }

    private static SignedDocument document(Organization partner, long serial) {
        return partner.enroll(EnrollmentRequest.create(HybridKeyPair.generate(), UUID.randomUUID(), "Box", Map.of(),
                Instant.now()), Instant.now(), Duration.ofDays(30), serial);
    }
}
