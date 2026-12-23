package com.imagunity.config;

import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.StudyListener;
import com.imagunity.dicom.web.StowService;
import com.imagunity.orchestration.SendOrchestrator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Branche l'entrée DICOM dans le cycle de vie de l'application. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "imagunity.dicom", name = "enabled", havingValue = "true", matchIfMissing = true)
class DicomInputConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DicomInputConfiguration.class);

    /** Ancienne route locale, lue seulement pour la signaler. */
    record FormerRoute(String calledAet) {
    }

    /** Ancienne règle de routage locale, lue seulement pour la signaler. */
    record FormerRule(String name) {
    }

    /**
     * Anciens réglages locaux encore présents (émetteurs, routes, routage par champ) : ils sont ignorés, la
     * configuration centrale décidant seule. Signalés au démarrage pour qu'on les retire. Lus comme Spring les lisait,
     * y compris en variables d'environnement indexées ({@code IMAGUNITY_DICOM_ROUTES_0_CALLED_AET}).
     */
    static List<String> leftoverSettings(Environment environment) {
        Binder binder = Binder.get(environment);
        List<String> found = new ArrayList<>();
        if (binder.bind("imagunity.dicom.allowed-calling-aets", Bindable.setOf(String.class))
                .map(aets -> aets.stream().anyMatch(a -> a != null && !a.isBlank())).orElse(false)) {
            found.add("imagunity.dicom.allowed-calling-aets");
        }
        if (binder.bind("imagunity.dicom.routes", Bindable.listOf(FormerRoute.class))
                .map(routes -> !routes.isEmpty()).orElse(false)) {
            found.add("imagunity.dicom.routes");
        }
        if (binder.bind("imagunity.dicom.routing-aet", String.class).map(aet -> !aet.isBlank()).orElse(false)) {
            found.add("imagunity.dicom.routing-aet");
        }
        if (binder.bind("imagunity.dicom.rules", Bindable.listOf(FormerRule.class))
                .map(rules -> !rules.isEmpty()).orElse(false)) {
            found.add("imagunity.dicom.rules");
        }
        return found;
    }

    /** Les études complètes sont confiées à l'orchestrateur (empaquetage, envoi, suivi d'état). */
    @Bean
    StudyListener studyListener(SendOrchestrator orchestrator) {
        return orchestrator::submit;
    }

    @Bean
    DicomStoreScp dicomStoreScp(DicomProperties properties, DicomLimitsProperties limits, StudyListener listener,
                                Environment environment) {
        List<String> leftovers = leftoverSettings(environment);
        if (!leftovers.isEmpty()) {
            LOG.warn("Réglages locaux de l'entrée DICOM ignorés, à retirer : {}. Émetteurs et routes viennent "
                    + "désormais de la configuration centrale (IMAGUNITY_DICOM_ALLOWED_CALLING_AETS, "
                    + "IMAGUNITY_DICOM_ROUTES_*, IMAGUNITY_DICOM_ROUTING_AET, IMAGUNITY_DICOM_RULES_*)", leftovers);
        }
        DicomStoreScp scp = new DicomStoreScp(properties.toConfig(), listener);
        scp.limits(limits.toLimits());
        return scp;
    }

    /** Réception STOW-RS (DICOMweb) : mêmes contrôles et même routage que le C-STORE. */
    @Bean
    StowService stowService(DicomStoreScp scp) {
        return new StowService(scp);
    }

    /**
     * Entrée DICOM, démarrée après le serveur web et arrêtée avant lui (phase par défaut, la dernière) : pendant ces
     * instants, {@link DicomStoreScp} refuse les dépôts STOW-RS qui arrivent par le serveur web (à réessayer).
     */
    @Bean
    SmartLifecycle dicomInputLifecycle(DicomStoreScp scp) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                try {
                    scp.start();
                } catch (IOException e) {
                    throw new UncheckedIOException("Impossible d'ouvrir l'entrée DICOM", e);
                }
                running = true;
            }

            @Override
            public void stop() {
                scp.stop();
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }
}
