package com.imagunity.configuration;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.SoftwareState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Comptes rendus de la box à l'annuaire : version appliquée, refus, état des appareils DICOM, logiciel. Un par
 * changement, et au moins un par heure.
 */
final class ConfigurationReports {

    /** Compte rendu renvoyé au moins à cet intervalle, même sans changement. */
    static final Duration REPORT_EVERY = Duration.ofHours(1);

    private final UUID boxId;
    private final Clock clock;
    private volatile Supplier<List<NodeCheck>> nodeChecks = List::of;
    /** Dernière demande d'essai traitée, reprise dans le compte rendu. */
    private volatile String answered;
    /** Logiciel de la box. Son lanceur peut changer sans redémarrage : il est confirmé après. */
    private volatile Supplier<SoftwareState> software = () -> null;
    private Instant reportedAt;
    private String reportedState;
    /** État décrit par le dernier compte rendu préparé : c'est lui que l'annuaire accuse, pas l'état du moment. */
    private String preparedState;

    ConfigurationReports(UUID boxId, Clock clock) {
        this.boxId = boxId;
        this.clock = clock;
    }

    void nodeChecks(Supplier<List<NodeCheck>> checks) {
        this.nodeChecks = checks;
    }

    List<NodeCheck> nodeChecks() {
        return nodeChecks.get();
    }

    void answered(String requestId) {
        this.answered = requestId;
    }

    void software(Supplier<SoftwareState> state) {
        this.software = state;
    }

    /** Compte rendu signé à envoyer, ou vide si rien n'a changé et que le dernier a moins d'une heure. */
    synchronized Optional<SignedDocument> due(CentralConfigurationStatus.View status, HybridKeyPair boxKeys) {
        List<NodeCheck> checks = nodeChecks.get();
        String answer = answered;
        SoftwareState running = software.get();
        String state = state(status, checks, answer) + "|" + running;
        Instant now = clock.instant();
        if (state.equals(reportedState) && reportedAt != null && now.isBefore(reportedAt.plus(REPORT_EVERY))) {
            return Optional.empty();
        }
        preparedState = state;
        return Optional.of(ConfigurationReport.of(boxId, status.sequence(), status.appliedAt(), status.refused(),
                status.refusal(), now).withNodes(checks).withAnswered(answer).withSoftware(running).sign(boxKeys));
    }

    /** Le dernier compte rendu préparé par {@link #due} a été reçu par l'annuaire. */
    synchronized void received() {
        reportedAt = clock.instant();
        reportedState = preparedState;
    }

    private static String state(CentralConfigurationStatus.View status, List<NodeCheck> checks, String answer) {
        StringBuilder state = new StringBuilder(status.sequence() + "/" + status.refused() + "/" + answer);
        checks.forEach(c -> state.append('|').append(c.state()));
        return state.toString();
    }
}
