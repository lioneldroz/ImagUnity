package com.imagunity.config;

import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.StudyListener;
import com.imagunity.dicom.web.StowService;
import com.imagunity.orchestration.SendOrchestrator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Branche l'entrée DICOM dans le cycle de vie de l'application. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "imagunity.dicom", name = "enabled", havingValue = "true", matchIfMissing = true)
class DicomInputConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DicomInputConfiguration.class);

    /** Les études complètes sont confiées à l'orchestrateur (empaquetage, envoi, suivi d'état). */
    @Bean
    StudyListener studyListener(SendOrchestrator orchestrator) {
        return orchestrator::submit;
    }

    @Bean
    DicomStoreScp dicomStoreScp(DicomProperties properties, DicomLimitsProperties limits, StudyListener listener,
                                Environment environment) {
        List<String> leftovers = FormerSettings.dicomInput(environment);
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
