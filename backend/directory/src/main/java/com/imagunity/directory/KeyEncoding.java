package com.imagunity.directory;

import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Clés en texte : encodage standard du JDK (X.509 pour une clé publique, PKCS#8 pour une clé privée) en base64. */
final class KeyEncoding {

    private KeyEncoding() {
    }

    static String text(Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /**
     * Relit une clé publique.
     *
     * @param what nature de la clé, dans le message d'erreur
     * @throws DirectoryException si elle est illisible
     */
    static PublicKey publicKey(String algorithm, String text, String what) {
        try {
            return KeyFactory.getInstance(algorithm)
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(text)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new DirectoryException(what + " " + algorithm + " illisible", e);
        }
    }

    /**
     * Relit une clé privée.
     *
     * @throws DirectoryException si elle est illisible
     */
    static PrivateKey privateKey(String algorithm, String text) {
        try {
            return KeyFactory.getInstance(algorithm)
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(text)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new DirectoryException("Clé privée " + algorithm + " illisible", e);
        }
    }
}
