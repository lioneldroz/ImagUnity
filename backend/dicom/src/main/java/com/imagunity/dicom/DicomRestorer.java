package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.exam.StudyRestorer;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.IncompatibleConnectionException;
import org.dcm4che3.net.InputStreamDataWriter;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/**
 * Restitue une étude reçue au PACS local, en deux temps :
 * <ol>
 *   <li><b>validation de toutes les instances</b> : fichier DICOM Part 10 lisible de bout en bout,
 *       UID valides, et identifiants (étude, série, instance, classe SOP) conformes au manifeste.
 *       Une seule instance invalide et rien n'est envoyé ;</li>
 *   <li><b>envoi C-STORE</b> dans une association, chaque instance dans sa syntaxe de transfert d'origine
 *       (aucune conversion, aucune perte), lue en flux depuis le fichier.</li>
 * </ol>
 * Les statuts d'avertissement du PACS (classe {@code Bxxx}) sont acceptés ; tout autre statut fait échouer
 * la restitution.
 */
public final class DicomRestorer implements StudyRestorer {

    private static final System.Logger LOG = System.getLogger(DicomRestorer.class.getName());
    private static final int MAX_PRESENTATION_CONTEXTS = 127;

    /** Instance validée, prête à être envoyée ; {@code dataset} sans les pixels, pour le choix des destinations. */
    private record Validated(Instance instance, String sopClassUid, String transferSyntaxUid, long datasetOffset,
                             Attributes dataset) {
    }

    /**
     * Choix des PACS de restitution par instance (routes entrantes de la configuration centralisée).
     */
    public interface Router {

        /**
         * PACS qui reçoivent cette instance venue de {@code origin}.
         *
         * @throws DicomValidationException si aucune route ne correspond : rien n'est restitué
         */
        List<RestoreConfig> targets(java.util.UUID origin, Attributes dataset) throws DicomValidationException;

        /** Nom lisible d'une destination, pour les journaux. */
        default String describe(RestoreConfig target) {
            return target.calledAet() + " (" + target.host() + ":" + target.port() + ")";
        }
    }

    /** Routeur de la configuration centralisée, relu à chaque étude ; vide : le PACS de la configuration locale. */
    private volatile java.util.function.Supplier<java.util.Optional<Router>> router = java.util.Optional::empty;

    /** Branche le choix des PACS par la configuration centralisée (appliqué sans redémarrage). */
    public void router(java.util.function.Supplier<java.util.Optional<Router>> router) {
        this.router = Objects.requireNonNull(router);
    }

    private record Pc(String sopClassUid, String transferSyntaxUid) {
    }

    private final RestoreConfig config;

    /**
     * Délais d'attente du PACS par défaut. Sans eux, un PACS qui accepte la connexion mais ne répond plus bloquerait
     * l'orchestrateur, et avec lui tous les envois et réceptions de la box. La réponse à chaque C-STORE a un délai
     * plus long : une instance volumineuse peut être longue à enregistrer.
     */
    static final DicomScu.Timeouts DEFAULT_TIMEOUTS = new DicomScu.Timeouts(java.time.Duration.ofSeconds(30),
            java.time.Duration.ofSeconds(30), java.time.Duration.ofMinutes(5), java.time.Duration.ofSeconds(30));

    private final DicomScu.Timeouts timeouts;

    public DicomRestorer(RestoreConfig config) {
        this(config, DEFAULT_TIMEOUTS);
    }

    DicomRestorer(RestoreConfig config, DicomScu.Timeouts timeouts) {
        this.config = Objects.requireNonNull(config, "config");
        this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
    }

    @Override
    public void restore(String studyInstanceUid, List<Instance> instances) throws IOException {
        restore(null, studyInstanceUid, instances);
    }

    @Override
    public void restore(java.util.UUID origin, String studyInstanceUid, List<Instance> instances) throws IOException {
        if (instances.isEmpty()) {
            throw new DicomValidationException("Étude sans instance");
        }
        List<Validated> validated = new ArrayList<>();
        for (Instance instance : instances) {
            validated.add(validate(studyInstanceUid, instance));
        }
        java.util.Optional<Router> routes = router.get();
        if (routes.isEmpty()) {
            send(config, validated);
            LOG.log(Level.INFO, "Étude restituée à {0} : {1} instance(s)", config.calledAet(), validated.size());
            return;
        }
        // Toutes les destinations choisies avant le premier envoi : une instance sans route n'envoie rien.
        Map<RestoreConfig, List<Validated>> byTarget = new LinkedHashMap<>();
        for (Validated v : validated) {
            for (RestoreConfig target : routes.get().targets(origin, v.dataset())) {
                byTarget.computeIfAbsent(target, t -> new ArrayList<>()).add(v);
            }
        }
        if (byTarget.isEmpty()) {
            throw new DicomValidationException("Aucune destination de restitution pour cette étude");
        }
        for (Map.Entry<RestoreConfig, List<Validated>> e : byTarget.entrySet()) {
            send(e.getKey(), e.getValue());
            LOG.log(Level.INFO, "Étude restituée à {0} : {1} instance(s)", routes.get().describe(e.getKey()),
                    e.getValue().size());
        }
    }

    private static Validated validate(String studyUid, Instance instance) throws DicomValidationException {
        try (DicomInputStream in = new DicomInputStream(instance.file().toFile())) {
            Attributes fmi = in.readFileMetaInformation();
            if (fmi == null) {
                throw new DicomValidationException("Méta-informations DICOM absentes");
            }
            long offset = in.getPosition();
            String cuid = fmi.getString(Tag.MediaStorageSOPClassUID);
            String iuid = fmi.getString(Tag.MediaStorageSOPInstanceUID);
            String tsuid = fmi.getString(Tag.TransferSyntaxUID);
            if (!DicomUids.isValid(cuid) || !DicomUids.isValid(iuid) || !DicomUids.isValid(tsuid)) {
                throw new DicomValidationException("UID invalide dans les méta-informations");
            }
            // Lecture complète du jeu de données (sans conserver les pixels) : un fichier tronqué
            // ou mal formé est refusé ici, pas par le PACS.
            in.setIncludeBulkData(IncludeBulkData.NO);
            Attributes ds = in.readDataset();
            require(iuid.equals(instance.sopInstanceUid()), "SOP Instance UID différent du manifeste");
            require(iuid.equals(ds.getString(Tag.SOPInstanceUID)), "SOP Instance UID incohérent dans le fichier");
            require(cuid.equals(ds.getString(Tag.SOPClassUID)), "SOP Class UID incohérent dans le fichier");
            require(studyUid.equals(ds.getString(Tag.StudyInstanceUID)), "Study Instance UID différent du manifeste");
            require(instance.seriesInstanceUid().equals(ds.getString(Tag.SeriesInstanceUID)),
                    "Series Instance UID différent du manifeste");
            return new Validated(instance, cuid, tsuid, offset, ds);
        } catch (DicomValidationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new DicomValidationException("Instance DICOM illisible ou mal formée", e);
        }
    }

    private static void require(boolean condition, String message) throws DicomValidationException {
        if (!condition) {
            throw new DicomValidationException(message);
        }
    }

    private void send(RestoreConfig config, List<Validated> instances) throws IOException {
        Map<Pc, Integer> contexts = new LinkedHashMap<>();
        for (Validated v : instances) {
            contexts.putIfAbsent(new Pc(v.sopClassUid(), v.transferSyntaxUid()), contexts.size() * 2 + 1);
        }
        if (contexts.size() > MAX_PRESENTATION_CONTEXTS) {
            throw new IOException("Trop de combinaisons classe SOP / syntaxe de transfert pour une association");
        }
        checkNotInterrupted();
        AAssociateRQ rq = new AAssociateRQ();
        rq.setCalledAET(config.calledAet());
        contexts.forEach((pc, id) -> rq.addPresentationContext(
                new PresentationContext(id, pc.sopClassUid(), pc.transferSyntaxUid())));

        List<String> failures = new ArrayList<>();
        try (DicomScu scu = new DicomScu("restore", config.callingAet(), timeouts)) {
            Association as;
            try {
                as = scu.connect(config.host(), config.port(), rq);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Connexion au PACS interrompue", e);
            } catch (IncompatibleConnectionException | GeneralSecurityException | IOException e) {
                throw new IOException("PACS " + config.calledAet() + " injoignable ou association refusée : "
                        + e.getMessage(), e);
            }
            for (Validated v : instances) {
                checkNotInterrupted();
                int status = store(as, v);
                if (status != Status.Success && (status & 0xF000) != 0xB000) {
                    failures.add(String.format("statut %04X", status));
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new IOException(failures.size() + " instance(s) refusée(s) par le PACS (" + failures.getFirst()
                    + (failures.size() > 1 ? ", …" : "") + ")");
        }
    }

    private static int store(Association as, Validated v) throws IOException {
        if (as.getTransferSyntaxesFor(v.sopClassUid()).stream().noneMatch(v.transferSyntaxUid()::equals)) {
            return Status.SOPclassNotSupported;
        }
        try (InputStream in = Files.newInputStream(v.instance().file())) {
            in.skipNBytes(v.datasetOffset());
            DimseRSP rsp = as.cstore(v.sopClassUid(), v.instance().sopInstanceUid(), Priority.NORMAL,
                    new InputStreamDataWriter(in), v.transferSyntaxUid());
            rsp.next();
            return rsp.getCommand().getInt(Tag.Status, -1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Envoi au PACS interrompu", e);
        }
    }

    /**
     * Arrête la restitution si le fil a été interrompu. dcm4che ne le remarque que s'il doit attendre : une réponse
     * du PACS déjà arrivée (acceptation de l'association, réponse au C-STORE) passe outre l'interruption, et les
     * instances suivantes partiraient quand même. Le statut d'interruption est conservé pour l'appelant.
     */
    private static void checkNotInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Restitution interrompue");
        }
    }
}
