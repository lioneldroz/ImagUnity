package com.imagunity.packaging;

import com.github.luben.zstd.ZstdInputStream;
import com.imagunity.domain.storage.FileDigests;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Dépaquette un paquet reçu et vérifie son intégrité avant toute restitution.
 *
 * <p>Le paquet vient d'un partenaire : il est traité comme une donnée non fiable.
 * <ul>
 *   <li>seules les entrées {@code instances/<UID>/<UID>.dcm} et {@code manifest.json} sont admises,
 *       fichiers ordinaires uniquement (pas de lien, pas de dossier, pas de chemin relatif) ;</li>
 *   <li>le manifeste est la dernière entrée et sa taille est bornée ;</li>
 *   <li>le volume décompressé total est borné, en-têtes de l'archive compris (protection contre les « bombes » de
 *       décompression), le nombre d'instances aussi ;</li>
 *   <li>chaque instance doit figurer au manifeste avec la même taille et la même empreinte SHA-256,
 *       sans doublon, sans manque et sans surplus.</li>
 * </ul>
 * En cas d'échec, les fichiers déjà extraits sont supprimés.
 */
public final class PackageReader {

    /** Instances admises : plus que n'en décrit un manifeste de taille maximale produit par une box. */
    private static final int MAX_INSTANCES = 50_000;

    private final long maxUnpackedSize;
    private final int maxInstances;

    /** @param maxUnpackedSize volume décompressé maximal accepté pour un paquet, en octets */
    public PackageReader(long maxUnpackedSize) {
        this(maxUnpackedSize, MAX_INSTANCES);
    }

    PackageReader(long maxUnpackedSize, int maxInstances) {
        if (maxUnpackedSize <= 0) {
            throw new IllegalArgumentException("Le volume maximal doit être positif");
        }
        this.maxUnpackedSize = maxUnpackedSize;
        this.maxInstances = maxInstances;
    }

    /**
     * Extrait le paquet dans {@code targetDir} ({@code <Series UID>/<SOP UID>.dcm}) et vérifie son contenu.
     *
     * @throws PackageIntegrityException si le paquet est illisible, incomplet, altéré ou non conforme
     */
    public UnpackedPackage unpack(Path packageFile, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        MessageDigest fileDigest = FileDigests.sha256();
        PackageExtraction extraction = new PackageExtraction(targetDir, maxUnpackedSize, maxInstances);
        try {
            try (InputStream file = Files.newInputStream(packageFile);
                 DigestInputStream digested = new DigestInputStream(new BufferedInputStream(file), fileDigest);
                 ZstdInputStream zstd = new ZstdInputStream(digested)) {
                extraction.extract(zstd);
                // Lire la fin du fichier pour que l'empreinte couvre tous ses octets.
                digested.transferTo(OutputStream.nullOutputStream());
            }
            ManifestCheck.verify(extraction.manifest(), extraction.files());
        } catch (IOException | RuntimeException e) {
            extraction.discard();
            if (e instanceof PackageIntegrityException pie) {
                throw pie;
            }
            throw new PackageIntegrityException("Paquet illisible : " + e.getMessage(), e);
        }
        return new UnpackedPackage(extraction.manifest(), instances(extraction), FileDigests.hex(fileDigest));
    }

    private static List<UnpackedPackage.Instance> instances(PackageExtraction extraction) {
        List<UnpackedPackage.Instance> instances = new ArrayList<>();
        for (PackageManifest.SeriesEntry series : extraction.manifest().series()) {
            for (PackageManifest.InstanceEntry instance : series.instances()) {
                instances.add(new UnpackedPackage.Instance(series.seriesInstanceUid(), instance,
                        extraction.files().get(instance.path()).file()));
            }
        }
        return instances;
    }
}
