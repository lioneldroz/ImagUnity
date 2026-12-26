package com.imagunity.directory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Logiciel d'une box, joint à son compte rendu signé : version en marche, et dernière version écartée après un essai
 * manqué (docs/reference/mises-a-jour-signees.md, § 4).
 *
 * @param version          version en marche
 * @param sequence         numéro de cette version, ou 0 si sa signature n'a pas été vérifiée (développement)
 * @param rejectedVersion  dernière version écartée, tant qu'une plus récente n'est pas confirmée, ou {@code null}
 * @param rejectedSequence son numéro, ou 0
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SoftwareState(String version, long sequence, String rejectedVersion, long rejectedSequence) {

    private static final int MAX_VERSION = 64;

    public SoftwareState {
        version = cut(version);
        rejectedVersion = rejectedSequence > 0 ? cut(rejectedVersion) : null;
    }

    private static String cut(String text) {
        return text == null || text.length() <= MAX_VERSION ? text : text.substring(0, MAX_VERSION);
    }
}
