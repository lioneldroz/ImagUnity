package com.imagunity.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.LauncherState;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.SoftwareState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Comptes rendus de la box à l'annuaire : quand ils partent, et ce qu'ils disent. */
class ConfigurationReportsTest {

    private static final HybridKeyPair BOX = HybridKeyPair.generate();

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-13T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };
    private final ConfigurationReports reports = new ConfigurationReports(UUID.randomUUID(), clock);

    private static CentralConfigurationStatus.View applied(long sequence, long refused, String refusal) {
        return new CentralConfigurationStatus.View(sequence, null, null, null, null, false, false, List.of(), refused,
                refusal, null, null, List.of(), null, null);
    }

    private NodeCheck echo(String error) {
        return new NodeCheck("pacs", clock.instant(), error, null, null, null);
    }

    private static ConfigurationReport read(Optional<SignedDocument> report) {
        return ConfigurationReport.verify(report.orElseThrow(), id -> Optional.of(BOX.publicKey()));
    }

    @Test
    void reportsAreSentOnChangeAndHourly() {
        assertThat(read(reports.due(applied(0, 0, null), BOX)).applied()).isZero();
        reports.received();
        assertThat(reports.due(applied(0, 0, null), BOX)).as("rien de neuf").isEmpty();

        ConfigurationReport refused = read(reports.due(applied(2, 3, "mot-clé inconnu"), BOX));
        assertThat(refused.applied()).isEqualTo(2);
        assertThat(refused.refused()).isEqualTo(3);
        assertThat(refused.refusal()).isEqualTo("mot-clé inconnu");
        assertThat(reports.due(applied(2, 3, "mot-clé inconnu"), BOX)).as("non reçu : renvoyé").isPresent();
        reports.received();

        now.set(clock.instant().plus(Duration.ofMinutes(59)));
        assertThat(reports.due(applied(2, 3, "mot-clé inconnu"), BOX)).isEmpty();
        now.set(clock.instant().plus(Duration.ofMinutes(1)));
        assertThat(reports.due(applied(2, 3, "mot-clé inconnu"), BOX)).as("toutes les heures").isPresent();
    }

    @Test
    void reportsCarryTheDevicesStateAndTheAnsweredRequest() {
        AtomicReference<List<NodeCheck>> checks = new AtomicReference<>(List.of(echo(null)));
        reports.nodeChecks(checks::get);
        assertThat(read(reports.due(applied(1, 0, null), BOX)).nodes()).singleElement()
                .satisfies(c -> assertThat(c.echoOk()).isTrue());
        reports.received();

        checks.set(List.of(echo("x".repeat(300))));
        assertThat(read(reports.due(applied(1, 0, null), BOX)).nodes()).singleElement()
                .satisfies(c -> assertThat(c.echoError()).as("raison tronquée").hasSize(200));
        reports.received();
        assertThat(reports.due(applied(1, 0, null), BOX)).isEmpty();

        reports.answered("demande-1");
        assertThat(read(reports.due(applied(1, 0, null), BOX)).answered())
                .as("réponse à la demande d'essai, aussitôt").isEqualTo("demande-1");
    }

    @Test
    void reportsCarryTheSoftwareOfTheBox() {
        assertThat(read(reports.due(applied(1, 0, null), BOX)).software()).isNull();
        SoftwareState software = new SoftwareState("0.15.0", 30, null, 0);
        AtomicReference<SoftwareState> running = new AtomicReference<>(software);
        reports.software(running::get);
        assertThat(read(reports.due(applied(1, 0, null), BOX)).software()).isEqualTo(software);
        reports.received();
        assertThat(reports.due(applied(1, 0, null), BOX)).isEmpty();

        running.set(software.withLauncher(new LauncherState("0.15.0", 2, null, 0, 1, null)));
        assertThat(read(reports.due(applied(1, 0, null), BOX)).software().launcher().sequence())
                .as("lanceur confirmé après le démarrage : annoncé aussitôt").isEqualTo(2);
    }

    @Test
    void aChangeDuringTheSendingOfAReportIsReportedAtOnce() {
        AtomicReference<List<NodeCheck>> checks = new AtomicReference<>(List.of(echo(null)));
        reports.nodeChecks(checks::get);
        assertThat(reports.due(applied(1, 0, null), BOX)).isPresent();
        checks.set(List.of(echo("connexion refusée")));
        reports.received();
        assertThat(read(reports.due(applied(1, 0, null), BOX)).nodes()).singleElement()
                .satisfies(c -> assertThat(c.echoError()).isEqualTo("connexion refusée"));
        reports.received();
        assertThat(reports.due(applied(1, 0, null), BOX)).as("rien de neuf").isEmpty();
    }
}
