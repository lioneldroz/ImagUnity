package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.rules.RoutingRule;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * Traitement d'une instance reçue, commun à C-STORE et STOW-RS : contrôles du jeu de données, choix des partenaires,
 * rangement sur le disque pour chacun, puis rattachement à l'étude. Sans réseau : l'instance arrive déjà écrite dans
 * un fichier temporaire (DICOM Part 10), que ce traitement range ou supprime.
 */
final class InstanceIntake {

    private static final System.Logger LOG = System.getLogger(InstanceIntake.class.getName());

    private final DicomInputConfig config;
    private final IncomingStore store;
    private final StudyAssembler assembler;
    /** Règles de routage de la configuration centralisée, si elle en fixe ; sinon celles de la configuration locale. */
    private final Supplier<Optional<List<RoutingRule>>> centralRouting;

    InstanceIntake(DicomInputConfig config, IncomingStore store, StudyAssembler assembler,
                   Supplier<Optional<List<RoutingRule>>> centralRouting) {
        this.config = config;
        this.store = store;
        this.assembler = assembler;
        this.centralRouting = centralRouting;
    }

    /**
     * Contrôle une instance écrite dans {@code temp}, la range pour chaque partenaire et la rattache à son étude.
     * Refusée, elle est supprimée.
     *
     * @param central       configuration centralisée lue pour cette instance
     * @param source        émetteur, pour les journaux et le suivi
     * @param expectedStudy étude imposée (STOW-RS), ou {@code null}
     * @throws DicomServiceException si l'instance est refusée ; son statut DICOM donne la cause
     */
    DicomStoreScp.Accepted accept(Optional<CentralInput> central, String source, String calledAet, Path temp,
                                  String cuid, String iuid, String tsuid, String expectedStudy)
            throws DicomServiceException {
        try {
            Attributes dataset;
            try (DicomInputStream in = new DicomInputStream(temp.toFile())) {
                in.setIncludeBulkData(IncludeBulkData.NO);
                dataset = in.readDatasetUntilPixelData();
            }
            String studyUid = dataset.getString(Tag.StudyInstanceUID);
            String seriesUid = dataset.getString(Tag.SeriesInstanceUID);
            if (!DicomUids.isValid(studyUid) || !DicomUids.isValid(seriesUid)) {
                throw new DicomServiceException(Status.CannotUnderstand, "Study ou Series Instance UID invalide");
            }
            if (expectedStudy != null && !expectedStudy.equals(studyUid)) {
                throw new DicomServiceException(DicomStoreScp.STUDY_MISMATCH,
                        "Instance d'une autre étude que celle de l'URL");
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
            // Toutes les copies sont en place : l'instance est rattachée à l'étude de chaque partenaire. Avant, un échec
            // de copie aurait laissé partir l'instance vers les premiers partenaires, refusée pourtant au PACS.
            for (int i = 0; i < destinations.size(); i++) {
                assembler.add(calledAet, destinations.get(i), source, studyUid, placed.get(i));
            }
            LOG.log(Level.DEBUG, "Instance reçue de {0} pour {1} → {2}", source, calledAet, destinations);
            return new DicomStoreScp.Accepted(cuid, iuid, studyUid, destinations);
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
     * Partenaires d'une instance : ceux de la configuration centralisée si elle fixe l'entrée DICOM ; sinon celui de
     * la route fixe, ou ceux de la première règle qui correspond.
     *
     * @throws DicomServiceException si aucune règle ne correspond : l'instance est refusée, le PACS la garde en échec
     */
    private List<String> destinations(Optional<CentralInput> central, String source, String calledAet,
                                      Attributes dataset) throws DicomServiceException {
        if (central.isPresent()) {
            try {
                return central.get().destinations(source, calledAet, dataset);
            } catch (IllegalArgumentException e) {
                throw new DicomServiceException(Status.ProcessingFailure, e.getMessage());
            }
        }
        Optional<String> fixed = config.destinationFor(calledAet);
        if (fixed.isPresent()) {
            return List.of(fixed.get());
        }
        List<RoutingRule> rules = centralRouting.get().orElse(config.rules());
        RoutingRule rule = rules.stream().filter(r -> r.matches(dataset)).findFirst().orElseThrow(() ->
                new DicomServiceException(Status.ProcessingFailure,
                        "Aucune règle de routage ne correspond à cette instance"));
        LOG.log(Level.DEBUG, "Règle de routage {0} appliquée", rule.name());
        return rule.destinations();
    }

    /**
     * Range l'instance pour chaque partenaire (déplacement vers le premier, copie vers les suivants). En cas d'échec,
     * les copies créées par cette réception sont retirées : rien n'est rattaché, le PACS reçoit un échec et renverra
     * l'instance. Un fichier qui existait déjà (même instance reçue plus tôt, déjà rattachée) est laissé en place.
     */
    private List<ReceivedInstance> place(String calledAet, List<String> destinations, Path temp, String studyUid,
                                         String seriesUid, String cuid, String iuid, String tsuid) throws IOException {
        List<Path> created = new ArrayList<>();
        List<ReceivedInstance> placed = new ArrayList<>();
        try {
            Path first = null;
            for (String destination : destinations) {
                Path target = store.finalPath(calledAet, destination, studyUid, seriesUid, iuid);
                boolean existed = Files.exists(target);
                if (first == null) {
                    store.commit(temp, target);
                    first = target;
                } else {
                    store.copy(first, target);
                }
                if (!existed) {
                    created.add(target);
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
