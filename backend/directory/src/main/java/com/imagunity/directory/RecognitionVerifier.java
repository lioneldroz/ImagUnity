package com.imagunity.directory;

import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import com.imagunity.crypto.TrustException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import tools.jackson.core.JacksonException;

/**
 * Vérification des reconnaissances de partenaires (fédération) : signées par la clé épinglée du responsable, de son
 * organisation, sans retour en arrière pour un même partenaire. Côté box, relais et service d'annuaire.
 */
public final class RecognitionVerifier {

    private final String organization;
    private final HybridPublicKey organizationKey;
    private final SerialMemory serials;

    public RecognitionVerifier(String organization, HybridPublicKey organizationKey, SerialMemory serials) {
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.serials = serials;
    }

    /**
     * Vérifie une reconnaissance et retient son numéro.
     *
     * @throws TrustException si elle est mal signée, d'une autre organisation, illisible, ou un retour en arrière
     */
    public Recognition verify(SignedDocument document) {
        if (!document.isSignedBy(organizationKey)) {
            throw new TrustException("Reconnaissance non signée par le responsable de l'organisation");
        }
        Recognition recognition = Json.read(document.payload(), Recognition.class, "Reconnaissance");
        Suite.require(recognition.suite());
        if (!organization.equals(recognition.organization())) {
            throw new TrustException("Reconnaissance d'une autre organisation : " + recognition.organization());
        }
        String partner = recognition.partner().fingerprint();
        if (partner.equals(organizationKey.fingerprint())) {
            throw new TrustException("Une organisation ne se reconnaît pas elle-même");
        }
        String name = "« " + recognition.partner().organization() + " »";
        serials.accept(key(partner), recognition.serial(), document.payload(), "la reconnaissance de " + name + " :",
                "Reconnaissance n° " + recognition.serial() + " de " + name
                        + " différente de celle déjà vue : refusée");
        return recognition;
    }

    /**
     * Clé de mémoire des numéros pour un partenaire : UUID de version 3, qui ne peut pas coïncider avec l'identifiant
     * (aléatoire, version 4) d'une box.
     */
    static UUID key(String partnerFingerprint) {
        return UUID.nameUUIDFromBytes(("imagunity-reconnaissance:" + partnerFingerprint)
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Vrai si ce document est une reconnaissance (et non une entrée de box), sans le vérifier. */
    static boolean isRecognition(SignedDocument document) {
        return Recognition.TYPE.equals(type(document));
    }

    /** Champ {@code type} d'un document signé, sans vérification ; vide s'il n'en a pas (entrée de box). */
    static String type(SignedDocument document) {
        try {
            return Json.MAPPER.readTree(document.payload()).path("type").asString("");
        } catch (JacksonException e) {
            return "";
        }
    }
}
