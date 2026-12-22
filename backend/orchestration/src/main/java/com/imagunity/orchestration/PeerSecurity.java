package com.imagunity.orchestration;

/**
 * Règles de sécurité des échanges avec les partenaires.
 *
 * @param authorization décide si l'on peut échanger avec un partenaire
 * @param signer        signe les messages envoyés et vérifie ceux reçus ({@code null} : messages non signés)
 * @param encryption    chiffre les paquets pour la box destinataire, déchiffre ceux reçus
 */
public record PeerSecurity(PeerAuthorization authorization, MessageSigner signer, PacketEncryption encryption) {

    /** Sans annuaire : tout partenaire appairé est accepté, messages non signés, paquets protégés par le transport. */
    public static PeerSecurity none() {
        return new PeerSecurity(PeerAuthorization.allowAll(), null, PacketEncryption.none());
    }
}
