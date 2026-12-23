package com.imagunity.dicom.input;

import java.net.InetAddress;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Accès à l'entrée DICOM de la configuration centralisée, partagé par les réceptions C-STORE et STOW-RS et par la
 * reprise des instances en attente. Sans elle, tout est refusé.
 *
 * <p>Lire {@link #current()} une seule fois par association ou par instance, puis contrôler et router avec la version
 * lue : elle peut changer entre-temps.
 */
final class CentralAccess {

    private volatile Supplier<Optional<CentralInput>> input = Optional::empty;

    void input(Supplier<Optional<CentralInput>> input) {
        this.input = Objects.requireNonNull(input);
    }

    /** Version en vigueur ; vide si la configuration centralisée ne décrit pas l'entrée DICOM. */
    Optional<CentralInput> current() {
        return input.get();
    }

    /** Émetteur autorisé par la configuration centralisée (aucun, sans elle). */
    static boolean admits(Optional<CentralInput> c, String callingAet, InetAddress from) {
        return c.isPresent() && c.get().callingAllowed(callingAet == null ? null : callingAet.trim(), from);
    }

    /** AET appelé accepté par la configuration centralisée (aucun, sans elle). */
    static boolean accepts(Optional<CentralInput> c, String calledAet) {
        return c.isPresent() && calledAet != null && c.get().calledKnown(calledAet.trim());
    }
}
