package com.imagunity.domain.inbound;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Persistance de la réception : fichiers proposés et transferts annoncés (port). */
public interface InboundRepository {

    void saveFile(InboundFile file);

    Optional<InboundFile> findFile(long transportFileId);

    /** Fichiers d'un partenaire portant ce nom, du plus récent au plus ancien. */
    List<InboundFile> findFiles(String peerName, String fileName);

    List<InboundFile> findFiles(InboundFile.State state);

    void saveTransfer(InboundTransfer transfer);

    Optional<InboundTransfer> findTransfer(String peerName, UUID transferId);

    Optional<InboundTransfer> findTransferByGroup(String peerName, String packageGroupId);

    List<InboundTransfer> findTransfers(InboundTransfer.State state);

    /** Derniers transferts reçus, du plus récemment modifié au plus ancien. */
    List<InboundTransfer> findRecentTransfers(int limit);

    /** Nombre de transferts reçus par état (états sans transfert absents). */
    Map<InboundTransfer.State, Long> countTransfersByState();

    /** Transferts terminés dont l'accusé n'est pas encore parti (cf. {@link InboundTransfer#awaitsAck()}). */
    List<InboundTransfer> findAwaitingAck();

    /**
     * Force sur le disque tout ce qui a été enregistré : la base peut différer ses écritures, et perdre les dernières à
     * un arrêt brutal. À appeler avant de supprimer un fichier, ou d'oublier un message, que ces enregistrements
     * remplacent.
     */
    void sync();

    /**
     * Efface des transferts restitués ou en échec, accusé envoyé, sans changement depuis cette date.
     *
     * @param limit transferts effacés au plus
     * @return nombre de transferts effacés
     */
    int deleteFinishedTransfers(Instant before, int limit);

    /** De même pour les fichiers qui n'existent plus sur le disque ({@code CONSUMED} ou {@code FAILED}). */
    int deleteFinishedFiles(Instant before, int limit);
}
