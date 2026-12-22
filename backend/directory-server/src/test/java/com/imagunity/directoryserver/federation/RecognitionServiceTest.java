package com.imagunity.directoryserver.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.TestDatabase;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reconnaissances signées avec une clé du responsable depuis remplacée. */
class RecognitionServiceTest {

    @Test
    void aRecognitionThatNoLongerVerifiesDoesNotBlockTheOtherPartners() {
        Organization former = new Organization("chu-exemple", HybridKeyPair.generate());
        Organization current = new Organization("chu-exemple", HybridKeyPair.generate());
        RecognitionStore store = new RecognitionStore(TestDatabase.create());
        RecognitionService service = new RecognitionService(store, "chu-exemple", current.publicKey(),
                Clock.systemUTC());
        SignedDocument old = recognize(former, "ancien");
        store.save(new com.imagunity.directory.RecognitionVerifier("chu-exemple", former.publicKey(),
                SerialMemory.inMemory()).verify(old), old, Instant.now());
        service.publish(recognize(current, "partenaire"));

        assertThat(service.active()).extracting(r -> r.partner().organization()).containsExactly("partenaire");
        assertThat(service.current()).as("servies telles quelles : les box vérifient").hasSize(2);
    }

    private static SignedDocument recognize(Organization by, String partner) {
        return by.recognize(new Recognition.Partner(partner, HybridKeyPair.generate().publicKey().encoded(),
                "https://" + partner + ".example", List.of("https://relais." + partner + ".example")),
                Recognition.Scope.none(), Instant.now(), Duration.ofDays(30));
    }
}
