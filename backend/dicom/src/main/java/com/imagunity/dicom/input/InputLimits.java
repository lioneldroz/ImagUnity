package com.imagunity.dicom.input;

import java.time.Duration;
import java.util.Set;

/**
 * Limites de l'entrée DICOM, face à un poste du réseau local malveillant ou défaillant.
 *
 * @param maxInstanceSize     plus grande instance acceptée, en octets (C-STORE et STOW-RS)
 * @param maxAssociations     associations DICOM ouvertes en même temps, au plus
 * @param idleTimeout         association sans échange au-delà de ce délai : fermée
 * @param requestTimeout      délai pour recevoir la demande d'association après la connexion
 * @param allowedSources      adresses ou réseaux (CIDR) admis à se connecter ; vide : toutes (l'AET appelant
 *                            reste contrôlé)
 */
public record InputLimits(long maxInstanceSize, int maxAssociations, Duration idleTimeout, Duration requestTimeout,
                          Set<String> allowedSources) {

    public InputLimits {
        if (maxInstanceSize < 1 || maxAssociations < 1) {
            throw new IllegalArgumentException("Limites DICOM invalides");
        }
        allowedSources = allowedSources == null ? Set.of() : Set.copyOf(allowedSources);
        SourceFilter.of(allowedSources); // refuse dès la configuration une source mal écrite
    }

    public static InputLimits defaults() {
        return new InputLimits(4L * 1024 * 1024 * 1024, 32, Duration.ofMinutes(2), Duration.ofSeconds(10), Set.of());
    }
}
