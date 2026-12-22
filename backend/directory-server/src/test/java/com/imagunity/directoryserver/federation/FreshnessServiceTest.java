package com.imagunity.directoryserver.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.TestDatabase;
import com.imagunity.directoryserver.entries.EntryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Fin de la délégation de la clé de fraîcheur : annoncée, sans arrêter le service. */
@ExtendWith(OutputCaptureExtension.class)
class FreshnessServiceTest {

    private static final Instant START = Instant.parse("2026-12-01T10:00:00Z");
    private static final Organization ORGANIZATION = new Organization("chu-exemple", HybridKeyPair.generate());
    private static final HybridKeyPair KEY = HybridKeyPair.generate();

    private Instant now = START;
    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    };

    private FreshnessService service(SignedDocument delegation) {
        DataSource database = TestDatabase.create();
        return new FreshnessService(new EntryStore(database), new RecognitionStore(database), ORGANIZATION.id(),
                ORGANIZATION.publicKey(), KEY, delegation, Duration.ofMinutes(10), clock);
    }

    @Test
    void theServiceStartsWithAnExpiredDelegationAndSaysSo(CapturedOutput log) {
        SignedDocument expired = ORGANIZATION.delegateFreshness(KEY.publicKey(), START.minus(Duration.ofDays(40)),
                Duration.ofDays(30), 1);

        FreshnessService service = service(expired);

        assertThat(service.current()).isPresent();
        assertThat(log).contains("ERROR").contains("depuis le 2026-11-21");
        SignedDocument foreign = new Organization("chu-exemple", HybridKeyPair.generate()).delegateFreshness(
                KEY.publicKey(), START.minus(Duration.ofDays(40)), Duration.ofDays(30), 1);
        assertThatThrownBy(() -> service(foreign)).as("expirée, et d'un autre responsable")
                .hasMessageContaining("inutilisable");
    }

    @Test
    void theEndOfTheDelegationIsAnnouncedEveryDayWithoutARestart(CapturedOutput log) {
        FreshnessService service = service(ORGANIZATION.delegateFreshness(KEY.publicKey(), START,
                Duration.ofDays(30), 1));
        service.current();
        assertThat(log).doesNotContain("proche de sa fin");

        now = START.plus(Duration.ofDays(24));
        service.current();
        service.current();
        assertThat(log.getOut().split("proche de sa fin", -1)).as("une fois par jour").hasSize(2);
        now = now.plus(Duration.ofDays(1));
        service.current();
        assertThat(log.getOut().split("proche de sa fin", -1)).hasSize(3);

        now = START.plus(Duration.ofDays(30));
        service.current();
        assertThat(log).contains("depuis le 2026-12-31");
    }
}
