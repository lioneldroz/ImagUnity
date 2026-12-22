package com.imagunity.directory;

import java.security.PublicKey;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Clé publique hybride (suite {@code IU1}) : une clé Ed25519 et une clé ML-DSA-65.
 *
 * @param ed25519 clé Ed25519
 * @param mlDsa65 clé ML-DSA-65
 */
public record HybridPublicKey(PublicKey ed25519, PublicKey mlDsa65) {

    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    public HybridPublicKey {
        Objects.requireNonNull(ed25519, "ed25519");
        Objects.requireNonNull(mlDsa65, "mlDsa65");
    }

    /** Forme publiée : chaque clé en X.509, encodée en base64. */
    public Encoded encoded() {
        return new Encoded(KeyEncoding.text(ed25519), KeyEncoding.text(mlDsa65));
    }

    /** Relit une clé publiée. */
    public static HybridPublicKey decode(Encoded encoded) {
        if (encoded == null || encoded.ed25519() == null || encoded.mlDsa65() == null) {
            throw new DirectoryException("Clé publique incomplète");
        }
        return new HybridPublicKey(KeyEncoding.publicKey(Suite.ED25519, encoded.ed25519(), "Clé publique"),
                KeyEncoding.publicKey(Suite.ML_DSA_65, encoded.mlDsa65(), "Clé publique"));
    }

    /** Empreinte : SHA-256 de {@code IU1}, puis des deux clés publiées, en hexadécimal. */
    public String fingerprint() {
        return HexFormat.of().formatHex(digest());
    }

    /**
     * Empreinte courte, à comparer hors bande (téléphone, papier) : les 120 premiers bits de l'empreinte en base 32,
     * par groupes de quatre, par exemple {@code K7QF-2MZD-XA4N-P3TB-9C6W-RE2H}.
     */
    public String shortCode() {
        byte[] bits = Arrays.copyOf(digest(), 15);
        StringBuilder code = new StringBuilder();
        int buffer = 0;
        int count = 0;
        for (byte b : bits) {
            buffer = (buffer << 8) | (b & 0xff);
            count += 8;
            while (count >= 5) {
                if (!code.isEmpty() && code.length() % 5 == 4) {
                    code.append('-');
                }
                code.append(BASE32.charAt((buffer >> (count - 5)) & 31));
                count -= 5;
            }
        }
        return code.toString();
    }

    /**
     * Vrai si {@code typed}, recopié à la main après vérification hors bande, est l'empreinte courte de cette clé :
     * tirets, espaces et casse ne comptent pas.
     */
    public boolean hasShortCode(String typed) {
        return TypedCode.compact(shortCode()).equals(TypedCode.compact(typed));
    }

    private byte[] digest() {
        Encoded e = encoded();
        return Digests.sha256(Suite.ID + "\n" + e.ed25519() + "\n" + e.mlDsa65());
    }

    /**
     * Forme publiée d'une clé hybride.
     *
     * @param ed25519 clé Ed25519 (X.509, base64)
     * @param mlDsa65 clé ML-DSA-65 (X.509, base64)
     */
    public record Encoded(String ed25519, String mlDsa65) {
    }
}
