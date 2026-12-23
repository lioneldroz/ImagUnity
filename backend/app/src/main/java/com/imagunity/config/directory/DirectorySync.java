package com.imagunity.config.directory;

import com.imagunity.config.dicom.AutomaticPairing;
import com.imagunity.config.dicom.DeviceChecks;
import com.imagunity.configuration.CentralRules;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Recognition;
import com.imagunity.orchestration.PeerHandshake;
import java.util.Optional;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Une lecture de l'annuaire, et tout ce qui en dépend : demande d'enrôlement, configuration centrale, essais des
 * appareils DICOM et appairage automatique.
 */
final class DirectorySync implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(DirectorySync.class);

    private final LocalDirectory directory;
    private final DirectoryClient client;
    private final PeerHandshake handshake;
    private final Executor executor;
    private final CentralRules rules;
    private final HybridKeyPair keys;
    private final AutomaticEnrollment enrollment;
    private final DeviceChecks devices;
    private final AutomaticPairing pairing;
    private final TestRequests tests;

    /** @param executor fil de l'orchestrateur, où la poignée de main est relancée */
    DirectorySync(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake, Executor executor,
                  CentralRules rules, HybridKeyPair keys, AutomaticEnrollment enrollment, DeviceChecks devices,
                  AutomaticPairing pairing, TestRequests tests) {
        this.directory = directory;
        this.client = client;
        this.handshake = handshake;
        this.executor = executor;
        this.rules = rules;
        this.keys = keys;
        this.enrollment = enrollment;
        this.devices = devices;
        this.pairing = pairing;
        this.tests = tests;
    }

    @Override
    public void run() {
        step("Lecture de l'annuaire", this::readDirectory);
        step("Envoi de la demande d'enrôlement", () -> enrollment.submitIfNeeded());
        step("Lecture de la configuration centrale", () -> rules.synchronizeWith(client, keys, this::testDevices));
        step("Appairage automatique", () -> pairing.pairMissing());
    }

    /**
     * Une erreur imprévue est journalisée sans sortir de la tâche : une exception non rattrapée arrêterait
     * définitivement la planification (plus de révocations ni de configurations reçues jusqu'au redémarrage de la box).
     */
    private static void step(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            LOG.error("{} en échec, nouvel essai au prochain intervalle", name, e);
        }
    }

    /**
     * Essaie les destinations nouvelles ou modifiées. Une demande d'essai du responsable les fait essayer toutes,
     * tout de suite, et le compte rendu part aussitôt en la nommant.
     */
    private void testDevices() {
        Optional<String> asked = tests.next(client);
        devices.checkDestinations(asked.isPresent());
        asked.ifPresent(rules::answered);
    }

    /** Lit l'annuaire, puis relance la poignée de main avec les partenaires pas encore liés. */
    void readDirectory() {
        client.reading(this::read);
        executor.execute(handshake::greetUnbound);
    }

    private void read() {
        // Preuve de fraîcheur d'abord : plus ancienne que les entrées lues ensuite, elle n'en signale aucune à tort.
        if (directory.freshnessChecked()) {
            directory.synchronizeFreshness(client::fetchFreshness);
        }
        LocalDirectory.SyncStatus status = directory.synchronize(client::fetch);
        if (status.error() == null) {
            LOG.debug("Annuaire lu : {} entrée(s) retenue(s), {} écartée(s)", status.accepted(), status.rejected());
        }
        if (directory.federated()) {
            directory.synchronizeRecognitions(client::fetchRecognitions);
            for (Recognition r : directory.activeRecognitions()) {
                String partner = r.partner().fingerprint();
                directory.synchronizePartnerFreshness(partner, () -> client.fetchPartnerFreshness(partner));
                directory.synchronizePartner(partner, () -> client.fetchPartnerEntries(partner));
            }
        }
        if (directory.incomplete()) {
            // Lecture par différence en défaut d'après la preuve de fraîcheur : la prochaine lecture est complète.
            client.resetCursors();
        }
    }
}
