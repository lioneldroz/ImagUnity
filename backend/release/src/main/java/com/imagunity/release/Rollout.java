package com.imagunity.release;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.imagunity.crypto.Json;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Déploiement par vagues : {@code deploiement.json}, à côté du manifeste publié. Il dit quelle part des box prend la
 * version, ou suspend le déploiement.
 *
 * <p>Ce fichier n'est pas signé, et n'a pas à l'être : il ne peut que faire attendre une box, ce que le serveur peut
 * déjà en cachant la version. Il n'en fait accepter aucune.
 *
 * @param sequence   version concernée
 * @param percentage part des box, de 0 à 100
 * @param paused     déploiement suspendu, quelle que soit la part
 */
@JsonIgnoreProperties(ignoreUnknown = true)
record Rollout(Long sequence, Integer percentage, Boolean paused) {

    Rollout {
        if (sequence == null || percentage == null || percentage < 0 || percentage > 100) {
            throw new ReleaseException("Déploiement illisible : numéro de version et part de 0 à 100 attendus");
        }
        paused = paused != null && paused;
    }

    static Rollout parse(String json) {
        return Json.read(json, Rollout.class, "Déploiement");
    }

    /**
     * Raison pour laquelle cette box attend, ou {@code null} si elle prend la version.
     *
     * @param box ce qui distingue cette box des autres
     */
    String waiting(String box, long version) {
        if (sequence != version) {
            return "déploiement pas encore décidé"; // publication en cours : les deux fichiers se suivent
        }
        if (paused) {
            return "déploiement suspendu";
        }
        return rank(box, version) < percentage ? null
                : "déploiement à " + percentage + " % des box, cette box attend une vague suivante";
    }

    /**
     * Rang de la box dans le déploiement, de 0 à 99. Fixe pour une version : élargir la part garde les box déjà
     * concernées. Différent d'une version à l'autre : ce ne sont pas toujours les mêmes box qui essuient les plâtres.
     */
    static int rank(String box, long version) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((version + "\n" + box)
                    .getBytes(StandardCharsets.UTF_8));
            return new BigInteger(1, digest).mod(BigInteger.valueOf(100)).intValue();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
