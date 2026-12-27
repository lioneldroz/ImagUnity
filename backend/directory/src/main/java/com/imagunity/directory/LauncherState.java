package com.imagunity.directory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/**
 * Lanceur d'une box sous systemd, tel que l'écrit son amorce ({@code lanceur/en-place.json}) et que la box le joint à
 * son compte rendu (docs/reference/mise-a-jour-du-lanceur.md).
 *
 * @param version          version du lanceur en place
 * @param sequence         son numéro, ou 0 pour un lanceur d'origine non signé
 * @param rejectedVersion  dernier lanceur écarté, tant qu'un plus récent n'est pas confirmé, ou {@code null}
 * @param rejectedSequence son numéro, ou 0
 * @param base             numéro de la base : ce que seul {@code installer.sh} peut changer
 * @param serverReadAt     dernière lecture réussie du serveur de mises à jour, ou {@code null} si la box n'en a pas
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LauncherState(String version, long sequence, String rejectedVersion, long rejectedSequence, int base,
                            Instant serverReadAt) {

    public LauncherState {
        version = SoftwareState.cut(version);
        rejectedVersion = rejectedSequence > 0 ? SoftwareState.cut(rejectedVersion) : null;
    }
}
