package com.imagunity.domain.transfer;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Persistance des transferts et de leurs paquets (port ; implémenté par le module persistence). */
public interface TransferRepository {

    void create(Transfer transfer);

    /** Enregistre l'état courant d'un transfert existant. */
    void update(Transfer transfer);

    Optional<Transfer> find(UUID id);

    /**
     * Transferts non terminés de cette étude, reçue sur cette destination DICOM, vers ce partenaire, du plus récent
     * au plus ancien. Il peut y en avoir plusieurs : des instances arrivées après l'empaquetage d'une étude partent
     * dans un transfert à elles.
     */
    List<Transfer> findActive(String studyInstanceUid, String calledAet, String destination);

    List<Transfer> findByStates(Set<TransferState> states);

    /** Derniers transferts, du plus récemment modifié au plus ancien. */
    List<Transfer> findRecent(int limit);

    /** Nombre de transferts par état (états sans transfert absents). */
    Map<TransferState, Long> countByState();

    /** Remplace les paquets d'un transfert. */
    void saveParts(UUID transferId, List<TransferPart> parts);

    /** Met à jour un paquet : fichier, taille et empreinte (après chiffrement), avancement dans le transport. */
    void updatePart(TransferPart part);

    /** Paquets d'un transfert, par rang croissant. */
    List<TransferPart> parts(UUID transferId);

    Optional<TransferPart> findPartByTransportFileId(long transportFileId);

    /**
     * Enregistre les instances empaquetées dans un transfert.
     *
     * @param sha256ByInstance empreinte du fichier DICOM envoyé, par SOP Instance UID
     */
    void saveInstances(UUID transferId, Map<String, String> sha256ByInstance);

    /**
     * Force sur le disque tout ce qui a été enregistré : la base peut différer ses écritures, et perdre les dernières à
     * un arrêt brutal. À appeler avant de supprimer un fichier que ces enregistrements remplacent.
     */
    void sync();

    /**
     * Instances empaquetées dans un transfert : empreinte du fichier DICOM par SOP Instance UID. Pour un transfert
     * d'une version antérieure de la box, vide, ou avec des empreintes {@code null} (contenu inconnu).
     */
    Map<String, String> instances(UUID transferId);

    /** Comme {@link #findActive}, transferts terminés compris. */
    List<Transfer> findByStudy(String studyInstanceUid, String calledAet, String destination);

    /**
     * Transferts terminés (confirmés ou en échec), sans changement depuis cette date, du plus ancien au plus récent.
     * Un transfert plus récent qu'un autre de la même étude, encore susceptible d'être relancé, n'y est pas : sans lui,
     * une relance remettrait chez le destinataire une version qu'il a remplacée.
     */
    List<Transfer> findFinishedBefore(Instant before, int limit);

    /** Efface ces transferts, avec leurs paquets et leurs instances. */
    void delete(List<UUID> transferIds);
}
