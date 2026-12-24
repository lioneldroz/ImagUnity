package com.imagunity.directory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.imagunity.crypto.HybridKemPublicKey;
import com.imagunity.crypto.HybridPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Entrée d'une box dans l'annuaire, signée par le responsable de l'organisation.
 *
 * @param suite            {@code IU1}
 * @param organization     organisation
 * @param boxId            identifiant stable de la box
 * @param displayName      nom affiché
 * @param signingKeys      clés de signature de la box
 * @param encryptionKeys   clés de chiffrement de la box : les paquets qui lui sont destinés sont chiffrés pour elles
 *                         ({@code null} pour une entrée antérieure au chiffrement applicatif, à réémettre)
 * @param transport        adresses de transport (par exemple {@code iu} : adresse de la file de réception IU-T)
 * @param serial           numéro d'émission ; seule l'entrée de numéro le plus haut compte
 * @param validFrom        début de validité
 * @param validUntil       fin de validité (exclue)
 * @param revoked          vrai si la box est révoquée
 * @param revokedAt        date de la révocation
 * @param revocationReason motif de la révocation
 * @param groups           groupes de la box (configuration centralisée), fixés par le responsable ; absents de
 *                         l'entrée signée quand il n'y en a pas, ce qui laisse identiques les entrées antérieures
 * @param protocols        versions du protocole que parle la box ({@link Protocols}) ; absentes de l'entrée signée
 *                         quand elle n'en annonce pas, ce qui vaut {@code iu1.0}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BoxEntry(String suite, String organization, UUID boxId, String displayName,
                       HybridPublicKey.Encoded signingKeys,
                       @JsonInclude(JsonInclude.Include.NON_NULL) HybridKemPublicKey.Encoded encryptionKeys,
                       Map<String, String> transport, long serial,
                       Instant validFrom, Instant validUntil, boolean revoked, Instant revokedAt,
                       String revocationReason,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> groups,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> protocols) {

    /** Nom de groupe : minuscules, chiffres et tirets. */
    private static final Pattern GROUP = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    /** Groupes au plus par box. */
    static final int MAX_GROUPS = 16;

    /** Vérifie et ordonne des noms de groupes. */
    public static List<String> groups(Collection<String> groups) {
        if (groups == null) {
            return List.of();
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String group : groups) {
            if (group == null || !GROUP.matcher(group).matches()) {
                throw new IllegalArgumentException("Nom de groupe invalide « " + group
                        + " » (minuscules, chiffres et tirets, 64 caractères au plus)");
            }
            if (!sorted.add(group)) {
                throw new IllegalArgumentException("Groupe en double : " + group);
            }
        }
        if (sorted.size() > MAX_GROUPS) {
            throw new IllegalArgumentException("Trop de groupes (" + sorted.size() + ", " + MAX_GROUPS + " au plus)");
        }
        return List.copyOf(sorted);
    }

    public BoxEntry {
        Objects.requireNonNull(organization, "organization");
        Objects.requireNonNull(boxId, "boxId");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(signingKeys, "signingKeys");
        Objects.requireNonNull(validFrom, "validFrom");
        Objects.requireNonNull(validUntil, "validUntil");
        transport = transport == null ? Map.of() : Map.copyOf(transport);
        groups = groups(groups);
        protocols = Protocols.of(protocols);
        if (serial < 1) {
            throw new IllegalArgumentException("Le numéro d'émission commence à 1");
        }
        if (!validUntil.isAfter(validFrom)) {
            throw new IllegalArgumentException("Fin de validité antérieure au début");
        }
    }

    /** Entrée sans version de protocole annoncée ({@code iu1.0}). */
    public BoxEntry(String suite, String organization, UUID boxId, String displayName,
                    HybridPublicKey.Encoded signingKeys, HybridKemPublicKey.Encoded encryptionKeys,
                    Map<String, String> transport, long serial, Instant validFrom, Instant validUntil,
                    boolean revoked, Instant revokedAt, String revocationReason, List<String> groups) {
        this(suite, organization, boxId, displayName, signingKeys, encryptionKeys, transport, serial, validFrom,
                validUntil, revoked, revokedAt, revocationReason, groups, List.of());
    }

    /** Versions du protocole parlées par la box : celles annoncées, ou {@code iu1.0}. */
    public List<String> announcedProtocols() {
        return Protocols.announced(protocols);
    }

    /** Entrée sans groupe. */
    public BoxEntry(String suite, String organization, UUID boxId, String displayName,
                    HybridPublicKey.Encoded signingKeys, HybridKemPublicKey.Encoded encryptionKeys,
                    Map<String, String> transport, long serial, Instant validFrom, Instant validUntil,
                    boolean revoked, Instant revokedAt, String revocationReason) {
        this(suite, organization, boxId, displayName, signingKeys, encryptionKeys, transport, serial, validFrom,
                validUntil, revoked, revokedAt, revocationReason, List.of());
    }

    /** Entrée sans clés de chiffrement. */
    public BoxEntry(String suite, String organization, UUID boxId, String displayName,
                    HybridPublicKey.Encoded signingKeys, Map<String, String> transport, long serial,
                    Instant validFrom, Instant validUntil, boolean revoked, Instant revokedAt,
                    String revocationReason) {
        this(suite, organization, boxId, displayName, signingKeys, null, transport, serial, validFrom, validUntil,
                revoked, revokedAt, revocationReason);
    }

    /** Clés de chiffrement de la box, si son entrée en publie. */
    public Optional<HybridKemPublicKey> encryptionKey() {
        return encryptionKeys == null ? Optional.empty() : Optional.of(HybridKemPublicKey.decode(encryptionKeys));
    }

    /** Clés de signature de la box. */
    public HybridPublicKey signingKey() {
        return HybridPublicKey.decode(signingKeys);
    }

    /** État de l'entrée à cette date. */
    public Status statusAt(Instant now) {
        if (revoked) {
            return Status.REVOKED;
        }
        if (now.isBefore(validFrom)) {
            return Status.NOT_YET_VALID;
        }
        return now.isBefore(validUntil) ? Status.ACTIVE : Status.EXPIRED;
    }

    /** Entrée renouvelée : numéro suivant, valide à partir de {@code from} pour {@code validity}. */
    BoxEntry renew(Instant from, Duration validity) {
        return renew(from, validity, protocols);
    }

    /** Entrée renouvelée avec ces versions du protocole (celles du dernier compte rendu de la box). */
    BoxEntry renew(Instant from, Duration validity, List<String> versions) {
        return new BoxEntry(suite, organization, boxId, displayName, signingKeys, encryptionKeys, transport, serial + 1,
                from, from.plus(validity), false, null, null, groups, versions);
    }

    /** Même box, révoquée : numéro suivant. */
    BoxEntry revoke(Instant at, String reason) {
        return new BoxEntry(suite, organization, boxId, displayName, signingKeys, encryptionKeys, transport, serial + 1,
                validFrom,
                validUntil, true, at, reason, groups, protocols);
    }

    /** État d'une entrée pour les échanges. */
    public enum Status {
        /** Valide : on peut échanger avec cette box. */
        ACTIVE,
        /** Révoquée par le responsable. */
        REVOKED,
        /** Validité terminée : à renouveler par le responsable. */
        EXPIRED,
        /** Pas encore valide. */
        NOT_YET_VALID
    }
}
