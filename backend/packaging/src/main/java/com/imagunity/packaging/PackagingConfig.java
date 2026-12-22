package com.imagunity.packaging;

/**
 * Réglages de l'empaquetage.
 *
 * @param maxPartSize      taille maximale du contenu d'un paquet, avant compression, en octets (900 Mo par défaut).
 *                         Au-delà, l'étude est découpée en plusieurs paquets, de préférence entre deux séries ; une
 *                         instance plus grande forme à elle seule un paquet
 * @param compressionLevel niveau de compression zstd (1 à 22 ; 3 par défaut, bon compromis vitesse / taux)
 */
public record PackagingConfig(long maxPartSize, int compressionLevel) {

    /** 900 Mo : un paquet se chiffre, se vérifie et se reprend en un bloc, dans un temps raisonnable. */
    public static final long DEFAULT_MAX_PART_SIZE = 900L * 1024 * 1024;
    public static final int DEFAULT_COMPRESSION_LEVEL = 3;

    public PackagingConfig {
        if (maxPartSize <= 0) {
            throw new IllegalArgumentException("La taille maximale d'un paquet doit être positive");
        }
        if (compressionLevel < 1 || compressionLevel > 22) {
            throw new IllegalArgumentException("Niveau de compression zstd invalide : " + compressionLevel);
        }
    }

    public static PackagingConfig defaults() {
        return new PackagingConfig(DEFAULT_MAX_PART_SIZE, DEFAULT_COMPRESSION_LEVEL);
    }
}
