package com.imagunity.orchestration;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.transfer.TransferPart;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Message d'annonce envoyé au destinataire une fois tous les paquets confiés au transport (sans attendre la fin de
 * leur dépôt sur les relais : le destinataire télécharge chaque paquet dès qu'il y est).
 *
 * <p>Il permet au destinataire de rattacher les fichiers reçus à un transfert, de vérifier
 * l'empreinte de chaque paquet de bout en bout, et de savoir quand il a tout reçu.
 * Il voyage chiffré de bout en bout par le transport ; il contient des identifiants DICOM
 * mais aucune donnée démographique du patient.
 *
 * @param transferId       transfert (identifiant de l'émetteur, repris dans l'accusé de réception)
 * @param packageGroupId   identifiant commun aux paquets, présent dans leurs manifestes et leurs noms
 * @param studyInstanceUid étude transférée
 * @param parts            paquets du transfert
 * @param announcedAt      émission de l'annonce : une relance porte une date plus récente, une relecture
 *                         (rattrapage après redémarrage) la même date ; {@code null} si absente
 */
public record TransferAnnouncement(UUID transferId, String packageGroupId, String studyInstanceUid,
                                   List<Part> parts, Instant announcedAt) {

    private static final int MAX_PARTS = 9999;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public TransferAnnouncement {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }

    /** Annonce sans date d'émission. */
    public TransferAnnouncement(UUID transferId, String packageGroupId, String studyInstanceUid, List<Part> parts) {
        this(transferId, packageGroupId, studyInstanceUid, parts, null);
    }

    /** Paquets d'un transfert tels que l'émetteur les annonce. */
    static List<Part> partsOf(List<TransferPart> parts) {
        return parts.stream().map(p -> new Part(p.index(), p.count(), p.file().getFileName().toString(), p.size(),
                p.sha256())).toList();
    }

    /** Ce qui rend l'annonce irrecevable (elle vient d'un partenaire, donc pas fiable) ; vide si elle est correcte. */
    Optional<String> problem() {
        if (transferId == null || !PacketName.isGroupId(packageGroupId)) {
            return Optional.of("identifiants");
        }
        if (!DicomUids.isValid(studyInstanceUid)) {
            return Optional.of("Study Instance UID");
        }
        int count = parts.size();
        if (count == 0 || count > MAX_PARTS) {
            return Optional.of("nombre de paquets");
        }
        Set<Integer> indexes = new HashSet<>();
        for (Part part : parts) {
            boolean ok = part.count() == count && part.index() >= 1 && part.index() <= count
                    && indexes.add(part.index())
                    && PacketName.matches(part.fileName(), packageGroupId, part.index(), count)
                    && part.size() > 0 && part.sha256() != null && SHA256.matcher(part.sha256()).matches();
            if (!ok) {
                return Optional.of("paquet " + part.index());
            }
        }
        return Optional.empty();
    }

    /**
     * @param index    rang du paquet, à partir de 1
     * @param count    nombre de paquets
     * @param fileName nom du fichier tel qu'il arrive chez le destinataire
     * @param size     taille du fichier, en octets
     * @param sha256   empreinte SHA-256 du fichier
     */
    public record Part(int index, int count, String fileName, long size, String sha256) {
    }
}
