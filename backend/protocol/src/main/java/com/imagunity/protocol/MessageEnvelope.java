package com.imagunity.protocol;

import com.imagunity.directory.Digests;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridKem;
import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKemPublicKey;
import com.imagunity.directory.Suite;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Enveloppe d'un message IU-MSG (spécification § 8.4) : contenu chiffré pour la box destinataire, avec la construction
 * du chiffrement applicatif des paquets (DHKEM X25519 + ML-KEM-768, HKDF-SHA256, AES-256-GCM), appliquée à un contenu
 * en mémoire. Le contenu est complété jusqu'à un palier (4, 16 ou 64 Kio) pour limiter ce que sa taille révèle.
 *
 * <pre>
 * "IU1M" | version (1 octet) | longueur de l'en-tête (2 octets) | en-tête JSON | AES-256-GCM(longueur ‖ contenu ‖ zéros)
 * </pre>
 * La clé, neuve pour chaque message, est dérivée avec l'empreinte de l'en-tête en contexte : toute modification de
 * l'en-tête ou du chiffré est détectée.
 */
public final class MessageEnvelope {

    static final int VERSION = 1;
    /** Paliers de taille du contenu complété. */
    static final int[] TIERS = {4 * 1024, 16 * 1024, 64 * 1024};
    /** Contenu maximal (le palier le plus haut, moins la longueur). */
    public static final int MAX_CONTENT = TIERS[TIERS.length - 1] - 4;
    private static final byte[] MAGIC = "IU1M".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_HEADER = 8 * 1024;
    private static final String CONTEXT = "IU1-message\n";

    private MessageEnvelope() {
    }

    /**
     * En-tête.
     *
     * @param suite     {@code IU1}
     * @param recipient empreinte de la clé de chiffrement du destinataire
     * @param x25519    encapsulation DHKEM X25519 (base64)
     * @param mlKem768  encapsulation ML-KEM-768 (base64)
     */
    record Header(String suite, String recipient, String x25519, String mlKem768) {
    }

    /** Chiffre ce contenu pour le destinataire. */
    public static byte[] seal(byte[] content, HybridKemPublicKey recipient) {
        if (content.length > MAX_CONTENT) {
            throw new ProtocolException("Message trop long : " + content.length + " octets (" + MAX_CONTENT
                    + " au plus)");
        }
        byte[] padded = new byte[tier(content.length + 4)];
        ByteBuffer.wrap(padded).putInt(content.length).put(content);
        return sealPadded(padded, recipient);
    }

    /** Chiffre un contenu déjà mis en forme (longueur, contenu, bourrage) ; les tests y passent des formes invalides. */
    static byte[] sealPadded(byte[] padded, HybridKemPublicKey recipient) {
        try {
            HybridKem.Encapsulated kem = HybridKem.encapsulate(recipient);
            Header header = new Header(Suite.ID, recipient.fingerprint(), kem.x25519(), kem.mlKem768());
            byte[] prefix = prefix(Codec.utf8(Codec.toJson(header)));
            byte[] headerDigest = Digests.sha256(prefix);
            SecretKey key = kem.secrets().aesKey(CONTEXT, headerDigest);
            byte[] sealed = gcm(Cipher.ENCRYPT_MODE, key, headerDigest, padded);
            return ByteBuffer.allocate(prefix.length + sealed.length).put(prefix).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("Chiffrement du message impossible : " + e.getMessage(), e);
        }
    }

    /**
     * Ouvre une enveloppe avec les clés de cette box.
     *
     * @throws ProtocolException si l'enveloppe n'est pas destinée à cette box, est altérée ou mal formée
     */
    public static byte[] open(byte[] envelope, HybridKemKeyPair keys) {
        ByteBuffer in = ByteBuffer.wrap(envelope);
        if (envelope.length < MAGIC.length + 3 || !Arrays.equals(Arrays.copyOf(envelope, MAGIC.length), MAGIC)) {
            throw new ProtocolException("Enveloppe de message non reconnue");
        }
        in.position(MAGIC.length);
        int version = in.get() & 0xff;
        if (version != VERSION) {
            throw new ProtocolException("Version d'enveloppe non prise en charge : " + version);
        }
        int headerLength = in.getShort() & 0xffff;
        if (headerLength == 0 || headerLength > MAX_HEADER || in.remaining() < headerLength) {
            throw new ProtocolException("En-tête d'enveloppe invalide");
        }
        byte[] headerBytes = new byte[headerLength];
        in.get(headerBytes);
        Header header = Codec.fromJson(new String(headerBytes, StandardCharsets.UTF_8), Header.class,
                "En-tête d'enveloppe");
        if (!Suite.ID.equals(header.suite())) {
            throw new ProtocolException("Suite non prise en charge : " + header.suite());
        }
        if (!keys.publicKey().fingerprint().equals(header.recipient())) {
            throw new ProtocolException("Message chiffré pour une autre box");
        }
        byte[] headerDigest = Digests.sha256(prefix(headerBytes));
        byte[] sealed = new byte[in.remaining()];
        in.get(sealed);
        try {
            SecretKey key = HybridKem.decapsulate(keys, header.x25519(), header.mlKem768())
                    .aesKey(CONTEXT, headerDigest);
            byte[] padded = gcm(Cipher.DECRYPT_MODE, key, headerDigest, sealed);
            // Moins de 4 octets : pas de longueur à lire. Le chiffrement authentifié ne prouve pas l'expéditeur (sa
            // clé éphémère n'est pas une signature) : n'importe qui peut sceller ce contenu pour cette box.
            if (padded.length < 4) {
                throw new ProtocolException("Longueur de message invalide");
            }
            int length = ByteBuffer.wrap(padded).getInt();
            if (length < 0 || length > padded.length - 4) {
                throw new ProtocolException("Longueur de message invalide");
            }
            return Arrays.copyOfRange(padded, 4, 4 + length);
        } catch (DirectoryException e) {
            throw new ProtocolException(e.getMessage(), e);
        } catch (AEADBadTagException e) {
            throw new ProtocolException("Message altéré, ou clé de chiffrement différente", e);
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("Déchiffrement du message impossible : " + e.getMessage(), e);
        }
    }

    static int tier(int length) {
        for (int tier : TIERS) {
            if (length <= tier) {
                return tier;
            }
        }
        throw new ProtocolException("Message trop long");
    }

    /** Clé à usage unique : nonce nul ; l'empreinte de l'en-tête est en données associées. */
    private static byte[] gcm(int mode, SecretKey key, byte[] headerDigest, byte[] data)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, new byte[12]));
        cipher.updateAAD(headerDigest);
        return cipher.doFinal(data);
    }

    private static byte[] prefix(byte[] header) {
        return ByteBuffer.allocate(MAGIC.length + 1 + 2 + header.length).put(MAGIC).put((byte) VERSION)
                .putShort((short) header.length).put(header).array();
    }
}
