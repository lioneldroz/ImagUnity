package com.imagunity.transport.iu.relay;

import com.imagunity.protocol.Codec;
import com.imagunity.protocol.ProtocolException;
import com.imagunity.transport.TransportException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;

/**
 * Clés Ed25519 qui donnent accès à un morceau ou à une file sur le relais. Enregistrées et transmises en PKCS#8,
 * base64url.
 */
public final class CapabilityKeys {

    private CapabilityKeys() {
    }

    public static KeyPair generate() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String encode(PrivateKey key) {
        return Codec.base64Url(key.getEncoded());
    }

    public static PrivateKey decode(String pkcs8) {
        try {
            return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(
                    Codec.fromBase64Url(pkcs8, "Clé privée")));
        } catch (GeneralSecurityException | ProtocolException e) {
            throw new TransportException("Clé privée de morceau illisible", e);
        }
    }
}
