package com.imagunity.directory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Base64;
import javax.crypto.DecapsulateException;
import javax.crypto.KDF;
import javax.crypto.KEM;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;

/**
 * Encapsulation hybride de la suite {@code IU1} : un secret X25519 et un secret ML-KEM-768, mêlés par HKDF-SHA256. La
 * clé obtenue reste secrète tant que l'un des deux algorithmes tient.
 */
public final class HybridKem {

    private static final String X25519 = "DHKEM";
    private static final String ML_KEM = "ML-KEM";

    private HybridKem() {
    }

    /**
     * Nouvel échange avec un destinataire.
     *
     * @param x25519   encapsulation X25519 à lui transmettre (base64)
     * @param mlKem768 encapsulation ML-KEM-768 à lui transmettre (base64)
     * @param secrets  secrets partagés, qui ne quittent pas l'émetteur
     */
    public record Encapsulated(String x25519, String mlKem768, Secrets secrets) {
    }

    /** Les deux secrets partagés d'un échange. */
    public static final class Secrets {

        private final SecretKey x25519;
        private final SecretKey mlKem;

        private Secrets(SecretKey x25519, SecretKey mlKem) {
            this.x25519 = x25519;
            this.mlKem = mlKem;
        }

        /**
         * Clé AES-256 : HKDF-SHA256 des deux secrets, avec l'usage et l'empreinte de l'en-tête en contexte.
         *
         * @param usage        usage de la clé (ASCII) : deux usages ne donnent jamais la même clé
         * @param headerDigest empreinte de l'en-tête : toute modification de l'en-tête change la clé
         */
        public SecretKey aesKey(String usage, byte[] headerDigest) throws GeneralSecurityException {
            byte[] context = ByteBuffer.allocate(usage.length() + headerDigest.length)
                    .put(usage.getBytes(StandardCharsets.US_ASCII)).put(headerDigest).array();
            return KDF.getInstance("HKDF-SHA256").deriveKey("AES",
                    HKDFParameterSpec.ofExtract().addIKM(mlKem).addIKM(x25519).thenExpand(context, 32));
        }
    }

    /** Tire deux secrets et les encapsule pour ce destinataire. */
    public static Encapsulated encapsulate(HybridKemPublicKey recipient) throws GeneralSecurityException {
        KEM.Encapsulated x25519 = KEM.getInstance(X25519).newEncapsulator(recipient.x25519()).encapsulate();
        KEM.Encapsulated mlKem = KEM.getInstance(ML_KEM).newEncapsulator(recipient.mlKem768()).encapsulate();
        return new Encapsulated(Base64.getEncoder().encodeToString(x25519.encapsulation()),
                Base64.getEncoder().encodeToString(mlKem.encapsulation()), new Secrets(x25519.key(), mlKem.key()));
    }

    /**
     * Retrouve les secrets d'un échange avec les clés de cette box.
     *
     * @throws DirectoryException si une encapsulation est illisible ou invalide
     */
    public static Secrets decapsulate(HybridKemKeyPair keys, String x25519, String mlKem768)
            throws GeneralSecurityException {
        SecretKey mlKem = decapsulate(ML_KEM, keys.mlKem768(), mlKem768);
        return new Secrets(decapsulate(X25519, keys.x25519(), x25519), mlKem);
    }

    private static SecretKey decapsulate(String algorithm, KeyPair pair, String encapsulation)
            throws GeneralSecurityException {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encapsulation == null ? "" : encapsulation);
        } catch (IllegalArgumentException e) {
            throw new DirectoryException("Encapsulation " + algorithm + " invalide (base64 illisible)", e);
        }
        try {
            return KEM.getInstance(algorithm).newDecapsulator(pair.getPrivate()).decapsulate(bytes);
        } catch (DecapsulateException e) {
            throw new DirectoryException("Encapsulation " + algorithm + " invalide", e);
        }
    }
}
