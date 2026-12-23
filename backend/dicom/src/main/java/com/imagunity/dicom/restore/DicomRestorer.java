package com.imagunity.dicom.restore;

import com.imagunity.dicom.DicomEcho;
import com.imagunity.dicom.DicomFiles;
import com.imagunity.dicom.DicomScu;
import com.imagunity.dicom.SopIds;
import com.imagunity.domain.exam.PacsBusyException;
import com.imagunity.domain.exam.PacsUnavailableException;
import com.imagunity.domain.exam.StudyRestorer;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.IncompatibleConnectionException;
import org.dcm4che3.net.InputStreamDataWriter;
import org.dcm4che3.net.Priority;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/**
 * Restitue une étude reçue aux PACS que désignent les routes entrantes de la configuration centralisée, en deux
 * temps (sans elles, rien n'est restitué : l'étude échoue avec la raison) :
 * <ol>
 *   <li><b>validation de toutes les instances</b> : fichier DICOM Part 10 lisible de bout en bout,
 *       UID valides, et identifiants (étude, série, instance, classe SOP) conformes au manifeste ; puis choix des
 *       PACS de chaque instance. Une seule instance invalide ou sans destination et rien n'est envoyé ;</li>
 *   <li><b>envoi C-STORE</b> dans une association par PACS, chaque instance dans sa syntaxe de transfert d'origine
 *       (aucune conversion, aucune perte), lue en flux depuis le fichier.</li>
 * </ol>
 * Les statuts d'avertissement du PACS (classe {@code Bxxx}) sont acceptés ; tout autre statut fait échouer
 * la restitution. Un PACS injoignable, ou qui ne répond plus, est signalé à part
 * ({@link PacsUnavailableException}) : l'étude pourra lui être envoyée à son retour. Plusieurs études peuvent être
 * restituées en même temps, mais une seule à la fois vers un même PACS ({@link PacsBusyException}).
 */
public final class DicomRestorer implements StudyRestorer {

    private static final System.Logger LOG = System.getLogger(DicomRestorer.class.getName());
    private static final int MAX_PRESENTATION_CONTEXTS = 127;

    /**
     * Délais d'attente du PACS par défaut. Sans eux, un PACS qui accepte la connexion mais ne répond plus bloquerait
     * l'orchestrateur, et avec lui tous les envois et réceptions de la box. La réponse à chaque C-STORE a un délai
     * plus long : une instance volumineuse peut être longue à enregistrer.
     */
    static final DicomScu.Timeouts DEFAULT_TIMEOUTS = new DicomScu.Timeouts(Duration.ofSeconds(30),
            Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofSeconds(30));

    /**
     * Choix des PACS de restitution par instance (routes entrantes de la configuration centralisée).
     */
    public interface Router {

        /**
         * PACS qui reçoivent cette instance venue de {@code origin}.
         *
         * @throws DicomValidationException si aucune route ne correspond : rien n'est restitué
         */
        List<RestoreConfig> targets(UUID origin, Attributes dataset) throws DicomValidationException;

        /** Vrai si ce PACS est toujours une destination possible. */
        default boolean uses(RestoreConfig target) {
            return true;
        }

        /** Nom lisible d'une destination, pour les journaux. */
        default String describe(RestoreConfig target) {
            return target.calledAet() + " (" + target.host() + ":" + target.port() + ")";
        }
    }

    /** Instance validée, prête à être envoyée : de quoi l'envoyer, sans son jeu de données. */
    private record Outgoing(Instance instance, SopIds ids, long datasetOffset) {

        String sopClassUid() {
            return ids.sopClassUid();
        }

        String transferSyntaxUid() {
            return ids.transferSyntaxUid();
        }
    }

    /** Instance validée et son jeu de données sans les pixels, gardé le temps de choisir ses destinations. */
    private record Validated(Outgoing outgoing, Attributes dataset) {
    }

    /** Combinaison classe SOP / syntaxe de transfert, négociée comme un contexte de présentation. */
    private record Pc(String sopClassUid, String transferSyntaxUid) {
    }

    /**
     * PACS trouvé injoignable : pendant cette durée, les études suivantes ne l'essaient pas, pour ne pas attendre
     * chacune son délai.
     */
    private static final Duration DOWN_FOR = Duration.ofMinutes(1);

    /**
     * PACS dont le dernier envoi n'a pas abouti.
     *
     * @param since quand il a été trouvé injoignable ; {@link Instant#MIN} s'il répond de nouveau
     */
    private record Down(RestoreConfig target, Instant since) {
    }

    private final Map<String, Down> down = new ConcurrentHashMap<>();
    /** PACS qui reçoivent une étude ; la fin de chacun se termine quand il se libère. */
    private final Map<String, CompletableFuture<Void>> busy = new ConcurrentHashMap<>();
    private final DicomScu.Timeouts timeouts;
    /** Routeur de la configuration centralisée, relu à chaque étude ; vide : restitution impossible. */
    private volatile Supplier<Optional<Router>> router = Optional::empty;

    public DicomRestorer() {
        this(DEFAULT_TIMEOUTS);
    }

    DicomRestorer(DicomScu.Timeouts timeouts) {
        this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
    }

    /** Branche le choix des PACS par la configuration centralisée (appliqué sans redémarrage). */
    public void router(Supplier<Optional<Router>> router) {
        this.router = Objects.requireNonNull(router);
    }

    @Override
    public void restore(UUID origin, String studyInstanceUid, List<Instance> instances) throws IOException {
        if (instances.isEmpty()) {
            throw new DicomValidationException("Étude sans instance");
        }
        Router routes = router.get().orElseThrow(() -> new DicomValidationException("Restitution non configurée : "
                + "la configuration centrale de la box n'a pas de route entrante"));
        // Toutes les instances validées et leurs destinations choisies avant le premier envoi. Chaque jeu de données
        // est relâché aussitôt ses destinations connues : seul le nécessaire à l'envoi reste en mémoire.
        Map<RestoreConfig, List<Outgoing>> byTarget = new LinkedHashMap<>();
        for (Instance instance : instances) {
            Validated v = validate(studyInstanceUid, instance);
            List<RestoreConfig> targets = routes.targets(origin, v.dataset());
            if (targets.isEmpty()) {
                throw new DicomValidationException(
                        "Aucune destination de restitution pour l'instance " + instance.sopInstanceUid());
            }
            for (RestoreConfig target : targets) {
                byTarget.computeIfAbsent(target, t -> new ArrayList<>()).add(v.outgoing());
            }
        }
        // Le PACS douteux d'abord : s'il ne répond toujours pas, les autres ne reçoivent pas l'étude à chaque essai.
        List<RestoreConfig> targets = byTarget.keySet().stream()
                .sorted(Comparator.comparing((RestoreConfig t) -> !down.containsKey(name(t)))).toList();
        Map<String, CompletableFuture<Void>> held = reserve(targets);
        try {
            Instant limit = Instant.now().minus(DOWN_FOR);
            for (RestoreConfig target : targets) {
                Down known = down.get(name(target));
                if (known != null && known.since().isAfter(limit)) {
                    throw new PacsUnavailableException(name(target), "PACS " + target.calledAet()
                            + " injoignable il y a moins d'une minute", null);
                }
            }
            for (RestoreConfig target : targets) {
                try {
                    send(target, byTarget.get(target));
                } catch (PacsUnavailableException e) {
                    down.put(name(target), new Down(target, Instant.now()));
                    throw e;
                }
                down.remove(name(target));
                release(name(target), held.remove(name(target)));
                LOG.log(Level.INFO, "Étude restituée à {0} : {1} instance(s)", routes.describe(target),
                        byTarget.get(target).size());
            }
        } finally {
            held.forEach(this::release);
        }
    }

    /** Réserve tous ces PACS, ou aucun : un envoi commencé n'est pas à refaire parce que le PACS suivant est pris. */
    private Map<String, CompletableFuture<Void>> reserve(List<RestoreConfig> targets) throws PacsBusyException {
        Map<String, CompletableFuture<Void>> held = new HashMap<>();
        for (RestoreConfig target : targets) {
            CompletableFuture<Void> mine = new CompletableFuture<>();
            CompletableFuture<Void> other = busy.putIfAbsent(name(target), mine);
            if (other != null) {
                held.forEach(this::release);
                throw new PacsBusyException(name(target), other);
            }
            held.put(name(target), mine);
        }
        return held;
    }

    private void release(String pacs, CompletableFuture<Void> mine) {
        busy.remove(pacs);
        mine.complete(null);
    }

    @Override
    public boolean reachable(String pacs) {
        Down known = down.get(pacs);
        if (known == null) {
            return true;
        }
        RestoreConfig target = known.target();
        if (!router.get().map(routes -> routes.uses(target)).orElse(false)) {
            down.remove(pacs); // la configuration a changé : l'étude ira peut-être ailleurs
            return true;
        }
        boolean answers = DicomEcho.answers(target.host(), target.port(), target.calledAet(), target.callingAet());
        down.put(pacs, new Down(target, answers ? Instant.MIN : Instant.now()));
        return answers;
    }

    private static String name(RestoreConfig target) {
        return target.calledAet() + "@" + target.host() + ":" + target.port() + "/" + target.callingAet();
    }

    private static Validated validate(String studyUid, Instance instance) throws DicomValidationException {
        try (DicomInputStream in = DicomFiles.open(instance.file())) {
            Attributes fmi = in.readFileMetaInformation();
            if (fmi == null) {
                throw new DicomValidationException("Méta-informations DICOM absentes");
            }
            long offset = in.getPosition();
            SopIds ids = SopIds.of(fmi);
            if (!ids.valid()) {
                throw new DicomValidationException("UID invalide dans les méta-informations");
            }
            // Lecture complète du jeu de données (sans conserver les pixels) : un fichier tronqué
            // ou mal formé est refusé ici, pas par le PACS.
            Attributes ds = in.readDataset();
            require(ids.sopInstanceUid().equals(instance.sopInstanceUid()), "SOP Instance UID différent du manifeste");
            require(ids.sopInstanceUid().equals(ds.getString(Tag.SOPInstanceUID)),
                    "SOP Instance UID incohérent dans le fichier");
            require(ids.sopClassUid().equals(ds.getString(Tag.SOPClassUID)),
                    "SOP Class UID incohérent dans le fichier");
            require(studyUid.equals(ds.getString(Tag.StudyInstanceUID)), "Study Instance UID différent du manifeste");
            require(instance.seriesInstanceUid().equals(ds.getString(Tag.SeriesInstanceUID)),
                    "Series Instance UID différent du manifeste");
            return new Validated(new Outgoing(instance, ids, offset), ds);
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

    private void send(RestoreConfig target, List<Outgoing> instances) throws IOException {
        AAssociateRQ rq = associationRequest(target, instances);
        checkNotInterrupted();
        List<String> failures = new ArrayList<>();
        try (DicomScu scu = new DicomScu("restore", target.callingAet(), timeouts)) {
            Association as;
            try {
                as = scu.connect(target.host(), target.port(), rq);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Connexion au PACS interrompue", e);
            } catch (IncompatibleConnectionException | GeneralSecurityException | IOException e) {
                String reason = "PACS " + target.calledAet() + " injoignable ou association refusée : "
                        + e.getMessage();
                throw DicomEcho.unavailable(e) ? new PacsUnavailableException(name(target), reason, e)
                        : new IOException(reason, e);
            }
            for (Outgoing o : instances) {
                checkNotInterrupted();
                store(target, as, o).ifPresent(failures::add);
            }
        }
        if (!failures.isEmpty()) {
            throw new IOException(failures.size() + " instance(s) refusée(s) par le PACS (" + failures.getFirst()
                    + (failures.size() > 1 ? ", …" : "") + ")");
        }
    }

    /** Demande d'association proposant chaque combinaison classe SOP / syntaxe de transfert des instances. */
    private static AAssociateRQ associationRequest(RestoreConfig target, List<Outgoing> instances) throws IOException {
        Map<Pc, Integer> contexts = new LinkedHashMap<>();
        for (Outgoing o : instances) {
            // Identifiants de contexte impairs (1, 3, 5…), comme l'exige la norme : 127 au plus par association.
            contexts.putIfAbsent(new Pc(o.sopClassUid(), o.transferSyntaxUid()), contexts.size() * 2 + 1);
        }
        if (contexts.size() > MAX_PRESENTATION_CONTEXTS) {
            throw new IOException("Trop de combinaisons classe SOP / syntaxe de transfert pour une association");
        }
        AAssociateRQ rq = new AAssociateRQ();
        rq.setCalledAET(target.calledAet());
        contexts.forEach((pc, id) -> rq.addPresentationContext(
                new PresentationContext(id, pc.sopClassUid(), pc.transferSyntaxUid())));
        return rq;
    }

    /** @return vide si le PACS a accepté l'instance ; sinon la raison du refus, en clair */
    private static Optional<String> store(RestoreConfig target, Association as, Outgoing o) throws IOException {
        if (!as.getTransferSyntaxesFor(o.sopClassUid()).contains(o.transferSyntaxUid())) {
            return Optional.of("classe SOP " + o.sopClassUid() + " non acceptée en syntaxe de transfert "
                    + o.transferSyntaxUid());
        }
        try (InputStream in = Files.newInputStream(o.instance().file())) {
            in.skipNBytes(o.datasetOffset());
            Attributes command;
            try {
                DimseRSP rsp = as.cstore(o.sopClassUid(), o.instance().sopInstanceUid(), Priority.NORMAL,
                        new InputStreamDataWriter(in), o.transferSyntaxUid());
                rsp.next();
                command = rsp.getCommand();
            } catch (IOException e) {
                throw new PacsUnavailableException(name(target), "PACS " + target.calledAet()
                        + " ne répond plus : " + e.getMessage(), e);
            }
            int status = command.getInt(Tag.Status, -1);
            if (accepted(status)) {
                return Optional.empty();
            }
            String comment = command.getString(Tag.ErrorComment);
            return Optional.of(String.format("instance %s : statut %04X%s", o.instance().sopInstanceUid(), status,
                    comment == null ? "" : ", " + comment));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Envoi au PACS interrompu", e);
        }
    }

    /** Succès ou avertissement ({@code Bxxx}) : l'instance est enregistrée par le PACS. */
    private static boolean accepted(int status) {
        return status == Status.Success || (status & 0xF000) == 0xB000;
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
