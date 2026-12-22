package com.imagunity.relay;

import com.imagunity.protocol.Codec;
import com.imagunity.protocol.ProtocolException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import org.springframework.http.HttpStatus;

/** Clés publiques de capacité (morceaux, files) : Ed25519, publiées en X.509, base64url. */
final class CapabilityKeys {

    private CapabilityKeys() {
    }

    /** @throws RelayException 400 si ce n'est pas une clé Ed25519 */
    static PublicKey decode(String encoded) {
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                    Codec.fromBase64Url(encoded, "Clé publique")));
        } catch (GeneralSecurityException | ProtocolException e) {
            throw new RelayException(HttpStatus.BAD_REQUEST, "Clé publique Ed25519 invalide");
        }
    }
}
