package com.imagunity.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Purge de l'historique des transferts, entre deux vraies box. */
class HistoryScenarioTest {

    /** Vieillit les transferts d'une étude dans la base d'une box arrêtée. */
    private static void age(Box box, String table, Studies.Study study, int days) throws SQLException {
        try (Connection base = DriverManager.getConnection("jdbc:h2:file:" + box.dataDir.resolve("imagunity"), "sa",
                "");
             PreparedStatement update = base.prepareStatement("UPDATE " + table + " SET "
                     + "created_at = DATEADD('DAY', ?, created_at), updated_at = DATEADD('DAY', ?, updated_at) "
                     + "WHERE study_uid = ?")) {
            update.setInt(1, -days);
            update.setInt(2, -days);
            update.setString(3, study.uid());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    @Test
    void eachBoxForgetsTheTransfersOlderThanItsOwnDuration() throws Exception {
        try (Bench bench = new Bench()) {
            Box a = bench.box(Box.Spec.of("box-a").route("IU_TO_B", "box-b"));
            Box b = bench.box(Box.Spec.of("box-b"));
            bench.connect(a, b);
            bench.keepHistory(a, 90); // et B un an, par défaut
            Studies.Study old = Studies.ct(1, 2);
            Studies.Study veryOld = Studies.ct(1, 2);
            for (Studies.Study study : new Studies.Study[] {old, veryOld}) {
                assertThat(a.cstore("IU_TO_B", study)).containsOnly(0);
                a.console.awaitSent(study.uid(), "ACKNOWLEDGED");
            }
            a.stop();
            b.stop();
            age(a, "transfer", old, 80);
            age(a, "transfer", veryOld, 100);
            age(b, "inbound_transfer", old, 100);
            age(b, "inbound_transfer", veryOld, 400);

            a.start(); // purge dans la minute, sans attendre 3 h : la box était arrêtée
            b.start();
            Waits.await(() -> a.console.sent(veryOld.uid()).isEmpty() && b.console.receivedState(veryOld.uid()) == null,
                    () -> "examen ancien oublié des deux box", Duration.ofSeconds(100));

            assertThat(a.console.sentState(old.uid())).as("80 jours sur 90").isEqualTo("ACKNOWLEDGED");
            assertThat(b.console.receivedState(old.uid())).as("100 jours sur 365").isEqualTo("RESTORED");
            assertThat(b.pacs.study(veryOld.uid())).as("le PACS garde l'examen").hasSize(2);

            // Renvoyé par le PACS, l'examen oublié repart comme un nouveau.
            assertThat(a.cstore("IU_TO_B", veryOld)).containsOnly(0);
            a.console.awaitSent(veryOld.uid(), "ACKNOWLEDGED");
            assertThat(b.console.receivedState(veryOld.uid())).isEqualTo("RESTORED");
        }
    }
}
