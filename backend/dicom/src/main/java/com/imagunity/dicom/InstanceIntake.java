package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.exam.ReceivedInstance;
import java.io.EOFException;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipException;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomStreamException;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * Traitement d'une instance reçue, commun à C-STORE et STOW-RS : contrôles du jeu de données, choix des partenaires,
 * rangement sur le disque pour chacun, puis rattachement à l'étude. Sans réseau : l'instance arrive déjà écrite dans
 * un fichier temporaire (DICOM Part 10), que ce traitement range ou supprime.
 */
final class InstanceIntake {

    private static final System.Logger LOG = System.getLogger(InstanceIntake.class.getName());

    /** Failure Reason STOW-RS : instance d'une autre étude que celle imposée par l'URL. */
    static final int STUDY_MISMATCH = 0xA900;

    private final IncomingStore store;
    private final StudyAssembler assembler;

    InstanceIntake(IncomingStore store, StudyAssembler assembler) {
        this.store = store;
        this.assembler = assembler;
    }

    /**
     * Contrôle une instance écrite dans {@code temp}, la range pour chaque partenaire et la rattache à son étude.
     * Refusée, elle est supprimée.
     *
     * @param central       entrée DICOM de la configuration centralisée, lue pour cette instance
     * @param source        émetteur, pour les journaux et le suivi
     * @param expectedStudy étude imposée (STOW-RS), ou {@code null}
     * @throws DicomServiceException si l'instance est refusée ; son statut DICOM donne la cause
     */
    AcceptedInstance accept(CentralInput central, String source, String calledAet, Path temp, String cuid,
                            String iuid, String tsuid, String expectedStudy)
            throws DicomServiceException {
        try {
            Attributes dataset = read(temp);
            String studyUid = dataset.getString(Tag.StudyInstanceUID);
            String seriesUid = dataset.getString(Tag.SeriesInstanceUID);
            if (!DicomUids.isValid(studyUid) || !DicomUids.isValid(seriesUid)) {
                throw new DicomServiceException(Status.CannotUnderstand, "Study ou Series Instance UID invalide");
            }
            if (expectedStudy != null && !expectedStudy.equals(studyUid)) {
                throw new DicomServiceException(STUDY_MISMATCH, "Instance d'une autre étude que celle de l'URL");
            }
            if (!iuid.equals(dataset.getString(Tag.SOPInstanceUID))) {
                throw new DicomServiceException(Status.CannotUnderstand,
                        "SOP Instance UID du jeu de données différent de celui de la commande");
            }
            // Contrôlé ici comme à la restitution : accepté à la source, il ferait échouer l'étude entière chez le
            // destinataire, alors que le PACS d'origine aurait déjà oublié l'instance.
            if (!cuid.equals(dataset.getString(Tag.SOPClassUID))) {
                throw new DicomServiceException(Status.CannotUnderstand,
                        "SOP Class UID du jeu de données différent de celui de la commande");
            }
            List<String> destinations = destinations(central, source, calledAet, dataset).stream().distinct().toList();
            if (destinations.isEmpty()) {
                throw new DicomServiceException(Status.ProcessingFailure, "Aucun partenaire pour cette instance");
            }
            List<ReceivedInstance> placed = place(calledAet, destinations, temp, studyUid, seriesUid, cuid, iuid,
                    tsuid);
            // Toutes les copies sont en place : l'instance est rattachée à l'étude de chaque partenaire. Avant, un
            // échec de copie aurait laissé partir l'instance vers les premiers partenaires, refusée pourtant au PACS.
            for (int i = 0; i < destinations.size(); i++) {
                assembler.add(calledAet, destinations.get(i), source, studyUid, placed.get(i));
            }
            LOG.log(Level.DEBUG, "Instance reçue de {0} pour {1} → {2}", source, calledAet, destinations);
            return new AcceptedInstance(cuid, iuid, studyUid, destinations);
        } catch (DicomServiceException e) {
            deleteQuietly(temp);
            LOG.log(Level.WARNING, "Instance refusée (émetteur {0}) : {1}", source, e.getMessage());
            throw e;
        } catch (IOException | RuntimeException e) {
            deleteQuietly(temp);
            LOG.log(Level.ERROR, "Échec de la réception d'une instance", e);
            throw new DicomServiceException(Status.ProcessingFailure, e);
        }
    }

    /**
     * Lit le fichier jusqu'au bout, pixels compris (sans les garder), comme à la restitution : tronqué, il ferait
     * échouer l'étude entière chez le destinataire.
     */
    private static Attributes read(Path temp) throws IOException {
        try (DicomInputStream in = DicomFiles.open(temp)) {
            return in.readDataset();
        } catch (EOFException e) {
            throw new DicomServiceException(Status.CannotUnderstand, "Fichier DICOM tronqué");
        } catch (DicomStreamException | ZipException | RuntimeException e) {
            throw new DicomServiceException(Status.CannotUnderstand, "Fichier DICOM illisible : " + e.getMessage());
        }
    }

    /**
     * Partenaires d'une instance, d'après les routes de la configuration centralisée.
     *
     * @throws DicomServiceException si aucune route ne correspond, ou si une box désignée n'est pas encore appairée :
     *                               l'instance est refusée, le PACS la garde en échec
     */
    private static List<String> destinations(CentralInput central, String source, String calledAet,
                                             Attributes dataset) throws DicomServiceException {
        try {
            return central.destinations(source, calledAet, dataset);
        } catch (RouteRefusedException e) {
            throw new DicomServiceException(Status.ProcessingFailure, e.getMessage());
        }
    }

    /**
     * Range l'instance pour chaque partenaire (déplacement vers le premier, copie vers les suivants). En cas d'échec,
     * les copies créées par cette réception sont retirées : rien n'est rattaché, le PACS reçoit un échec et renverra
     * l'instance. Une version reçue plus tôt a son propre fichier : elle n'est pas touchée.
     */
    private List<ReceivedInstance> place(String calledAet, List<String> destinations, Path temp, String studyUid,
                                         String seriesUid, String cuid, String iuid, String tsuid) throws IOException {
        List<Path> created = new ArrayList<>();
        List<ReceivedInstance> placed = new ArrayList<>();
        try {
            Path first = null;
            for (String destination : destinations) {
                Path target = store.finalPath(calledAet, destination, studyUid, seriesUid, iuid);
                created.add(target); // avant le rangement : il peut échouer une fois le fichier en place
                if (first == null) {
                    store.commit(temp, target);
                    first = target;
                } else {
                    store.copy(first, target);
                }
                placed.add(new ReceivedInstance(cuid, iuid, seriesUid, tsuid, target, Files.size(target)));
            }
            return placed;
        } catch (IOException | RuntimeException e) {
            created.forEach(InstanceIntake::deleteQuietly);
            throw e;
        }
    }

    /** Supprime un fichier ; un échec est seulement signalé dans le journal. */
    static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Fichier temporaire non supprimé : " + file, e);
        }
    }
}
