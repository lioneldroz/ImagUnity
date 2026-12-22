package com.imagunity.packaging;

import com.imagunity.domain.exam.DicomUids;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Contrôle du manifeste d'un paquet reçu : cohérent, et décrivant exactement les fichiers extraits (même taille, même
 * empreinte, sans doublon, sans manque et sans surplus).
 */
final class ManifestCheck {

    private ManifestCheck() {
    }

    /** @param extracted fichiers extraits, par chemin dans l'archive */
    static void verify(PackageManifest manifest, Map<String, PackageExtraction.Extracted> extracted)
            throws PackageIntegrityException {
        if (manifest == null) {
            throw new PackageIntegrityException("Manifeste absent");
        }
        if (!PackageManifest.FORMAT.equals(manifest.format()) || manifest.version() != PackageManifest.VERSION) {
            throw new PackageIntegrityException("Format de paquet non pris en charge");
        }
        if (manifest.partIndex() < 1 || manifest.partIndex() > manifest.partCount()) {
            throw new PackageIntegrityException("Numérotation du paquet incohérente");
        }
        if (!DicomUids.isValid(manifest.studyInstanceUid())) {
            throw new PackageIntegrityException("Study Instance UID invalide dans le manifeste");
        }
        if (manifest.packageGroupId() == null || manifest.packageGroupId().isBlank()) {
            throw new PackageIntegrityException("Groupe de paquets absent du manifeste");
        }
        int expected = 0;
        Set<String> listed = new HashSet<>();
        for (PackageManifest.SeriesEntry series : manifest.series()) {
            for (PackageManifest.InstanceEntry instance : series.instances()) {
                expected++;
                String path = PackageManifest.entryPath(series.seriesInstanceUid(), instance.sopInstanceUid());
                if (!path.equals(instance.path())) {
                    throw new PackageIntegrityException("Chemin incohérent dans le manifeste");
                }
                // Une instance listée deux fois compenserait, dans le décompte, une instance du paquet non listée.
                if (!listed.add(path)) {
                    throw new PackageIntegrityException("Instance listée deux fois dans le manifeste");
                }
                PackageExtraction.Extracted x = extracted.get(path);
                if (x == null) {
                    throw new PackageIntegrityException("Instance du manifeste absente du paquet");
                }
                if (x.size() != instance.size() || !x.sha256().equalsIgnoreCase(instance.sha256())) {
                    throw new PackageIntegrityException("Instance altérée (taille ou empreinte différente)");
                }
            }
        }
        if (expected != extracted.size()) {
            throw new PackageIntegrityException("Instance du paquet absente du manifeste");
        }
        if (expected == 0) {
            throw new PackageIntegrityException("Paquet sans instance");
        }
        PackageManifest.Totals part = manifest.partTotals();
        PackageManifest.Totals study = manifest.studyTotals();
        if (study == null || study.instances() < part.instances() || study.bytes() < part.bytes()) {
            throw new PackageIntegrityException("Totaux de l'étude absents ou incohérents dans le manifeste");
        }
    }
}
