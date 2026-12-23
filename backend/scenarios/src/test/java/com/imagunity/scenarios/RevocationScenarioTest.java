package com.imagunity.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Scénarios d'annuaire : révocation d'une box par le responsable, expiration puis renouvellement d'une entrée. Une box
 * révoquée ou expirée ne reçoit plus rien et n'envoie plus rien ; aucun examen n'atteint le PACS d'en face.
 *
 * <p>Chaque scénario part d'une organisation neuve : une révocation est définitive.
 */
class RevocationScenarioTest {

    private Bench bench;
    private Box a;
    private Box b;

    private void start(Duration validityOfB) {
        bench = new Bench();
        a = bench.box(Box.Spec.of("box-a").route("IU_TO_B", "box-b"));
        b = bench.box(Box.Spec.of("box-b"));
        bench.responsible.enroll(b, validityOfB);
        bench.connect(a, b);
    }

    @BeforeEach
    void noBench() {
        bench = null;
    }

    @AfterEach
    void stop() {
        if (bench != null) {
            bench.close();
        }
    }

    /** Envoie un examen et attend qu'il arrive (le banc fonctionne avant la panne d'annuaire simulée). */
    private void sendSuccessfully() throws Exception {
        Studies.Study study = Studies.ct(1, 2);
        assertThat(a.cstore("IU_TO_B", study)).containsOnly(0);
        a.console.awaitSent(study.uid(), "ACKNOWLEDGED");
        assertThat(b.pacs.study(study.uid())).hasSize(2);
    }

    private static void awaitStatus(Box observer, UUID box, String status) {
        Waits.await(() -> observer.console.directoryView(box).map(v -> status.equals(v.path("status").asString()))
                .orElse(false), observer.spec.name() + " voit " + box + " " + status);
    }

    @Test
    void aRevokedRecipientReceivesNothingMore() throws Exception {
        start(Duration.ofDays(30));
        sendSuccessfully();

        bench.responsible.revoke(b, "box volée (scénario)");
        awaitStatus(a, b.boxId(), "REVOKED");
        Studies.Study study = Studies.ct(1, 2);

        assertThat(a.cstore("IU_TO_B", study)).as("l'entrée DICOM accepte l'examen").containsOnly(0);

        a.console.awaitSent(study.uid(), "FAILED");
        assertThat(a.console.sentError(study.uid()))
                .contains("révoquée");
        Waits.never(() -> !b.pacs.study(study.uid()).isEmpty(), "examen reçu par une box révoquée",
                Duration.ofSeconds(3));
        assertThat(a.console.retry(study.uid())).as("relance acceptée par la console").isEqualTo(200);
        a.console.awaitSent(study.uid(), "FAILED");
        assertThat(b.pacs.study(study.uid())).as("toujours rien chez B").isEmpty();
    }

    @Test
    void aRevokedSenderCanNoLongerDeliverAnything() throws Exception {
        start(Duration.ofDays(30));
        sendSuccessfully();

        bench.responsible.revoke(a, "box compromise (scénario)");
        awaitStatus(b, a.boxId(), "REVOKED");
        awaitStatus(a, a.boxId(), "REVOKED");
        bench.relay.awaitView(a, "REVOKED");
        Studies.Study study = Studies.ct(1, 2);

        // La box révoquée reçoit encore de son PACS, mais le relais refuse ses dépôts : son transfert échoue.
        assertThat(a.cstore("IU_TO_B", study)).containsOnly(0);

        a.console.awaitSent(study.uid(), "FAILED");
        assertThat(a.console.sentError(study.uid()))
                .as("refus du relais").contains("REVOKED");
        Waits.never(() -> !b.pacs.study(study.uid()).isEmpty(), "examen d'une box révoquée restitué",
                Duration.ofSeconds(3));
        assertThat(b.console.receivedState(study.uid())).as("rien n'est restitué").isNotEqualTo("RESTORED");
    }

    @Test
    void anExpiredRecipientIsRefusedUntilItsEntryIsRenewed() throws Exception {
        start(Duration.ofSeconds(40)); // entrée de B valable encore 40 s
        sendSuccessfully();

        awaitStatus(a, b.boxId(), "EXPIRED");
        Studies.Study study = Studies.ct(1, 2);
        assertThat(a.cstore("IU_TO_B", study)).containsOnly(0);

        a.console.awaitSent(study.uid(), "FAILED");
        assertThat(a.console.sentError(study.uid())).contains("expirée");
        assertThat(b.pacs.study(study.uid())).isEmpty();

        // Le responsable renouvelle l'entrée ; l'opérateur relance.
        bench.responsible.renew(b, Duration.ofDays(30));
        awaitStatus(a, b.boxId(), "ACTIVE");
        awaitStatus(b, b.boxId(), "ACTIVE");
        bench.relay.awaitView(b, "ACTIVE");
        assertThat(a.console.retry(study.uid())).isEqualTo(200);

        a.console.awaitSent(study.uid(), "ACKNOWLEDGED");
        assertThat(b.pacs.study(study.uid())).hasSize(2);
    }
}
