package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationHandler;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.TransferCapability;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.pdu.UserIdentityAC;
import org.dcm4che3.net.service.BasicCEchoSCP;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;
import org.dcm4che3.net.service.DicomServiceRegistry;

/**
 * Entrée DICOM de la box : un SCP C-STORE (et C-ECHO) sur le réseau local, et le point d'entrée des dépôts STOW-RS.
 *
 * <p>Pour le PACS, la box est une destination DICOM ordinaire. Sources, AET appelés et routes viennent de la
 * configuration centralisée ({@link CentralInput}) : tant qu'elle ne décrit pas l'entrée DICOM, tout est refusé.
 * Contrôles appliqués :
 * <ul>
 *   <li>l'émetteur (AET appelant, et adresse si la configuration en fixe une) doit être une source déclarée ;</li>
 *   <li>l'AET appelé doit être accepté par la configuration ;</li>
 *   <li>les UID doivent être valides, et le SOP Instance UID du jeu de données doit
 *       correspondre à celui de la commande ;</li>
 *   <li>l'espace disque libre doit rester au-dessus du seuil configuré.</li>
 * </ul>
 * Les instances sont écrites telles que reçues (aucune modification), puis confiées à {@link InstanceIntake}, qui les
 * contrôle, les range et les regroupe par étude. {@link DiskGuard} protège le disque pendant l'écriture.
 *
 * <p>La configuration centralisée est lue une seule fois par association et par instance :
 * une instance est contrôlée et routée par une même version de la configuration, même si elle change entre-temps.
 */
public final class DicomStoreScp implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(DicomStoreScp.class.getName());

    /** Failure Reason STOW-RS : instance d'une autre étude que celle imposée par l'URL. */
    static final int STUDY_MISMATCH = 0xA900;

    /**
     * Limites de l'entrée DICOM, face à un poste du réseau local malveillant ou défaillant.
     *
     * @param maxInstanceSize     plus grande instance acceptée, en octets (C-STORE et STOW-RS)
     * @param maxAssociations     associations DICOM ouvertes en même temps, au plus
     * @param idleTimeout         association sans échange au-delà de ce délai : fermée
     * @param requestTimeout      délai pour recevoir la demande d'association après la connexion
     * @param allowedSources      adresses ou réseaux (CIDR) admis à se connecter ; vide : toutes (l'AET appelant
     *                            reste contrôlé)
     */
    public record Limits(long maxInstanceSize, int maxAssociations, Duration idleTimeout, Duration requestTimeout,
                         Set<String> allowedSources) {

        public Limits {
            if (maxInstanceSize < 1 || maxAssociations < 1) {
                throw new IllegalArgumentException("Limites DICOM invalides");
            }
            allowedSources = allowedSources == null ? Set.of() : Set.copyOf(allowedSources);
            SourceFilter.of(allowedSources); // refuse dès la configuration une source mal écrite
        }

        public static Limits defaults() {
            return new Limits(4L * 1024 * 1024 * 1024, 32, Duration.ofMinutes(2), Duration.ofSeconds(10), Set.of());
        }
    }

    /**
     * Instance acceptée.
     *
     * @param sopClassUid    classe SOP
     * @param sopInstanceUid instance
     * @param studyUid       étude
     * @param destinations   partenaires destinataires
     */
    public record Accepted(String sopClassUid, String sopInstanceUid, String studyUid, List<String> destinations) {
    }

    /** Instance refusée par STOW-RS, avec ses UID s'ils ont pu être lus. */
    public static final class Refused extends DicomServiceException {

        private final String sopClassUid;
        private final String sopInstanceUid;

        Refused(int status, String message, String sopClassUid, String sopInstanceUid) {
            super(status, message);
            this.sopClassUid = sopClassUid;
            this.sopInstanceUid = sopInstanceUid;
        }

        public String sopClassUid() {
            return sopClassUid;
        }

        public String sopInstanceUid() {
            return sopInstanceUid;
        }
    }

    private final DicomInputConfig config;
    private final IncomingStore store;
    private final StudyAssembler assembler;
    private final DiskGuard disk;
    private final InstanceIntake intake;

    private volatile Limits limits = Limits.defaults();
    /** Sources admises des limites, lues une fois : contrôlées à chaque association. */
    private volatile SourceFilter sources = SourceFilter.ANY;
    /** Entrée DICOM de la configuration centralisée, si elle en fixe une ; sinon l'entrée refuse tout. */
    private volatile Supplier<Optional<CentralInput>> central = Optional::empty;
    /** Attente au plus, à l'arrêt, de la fin des réceptions et des signalements d'études en cours. */
    private volatile Duration stopTimeout = Duration.ofSeconds(10);

    private Device device;
    private ExecutorService executor;
    private ScheduledExecutorService scheduler;
    /**
     * Instances retrouvées au démarrage, dont l'AET appelé n'est pas (encore) accepté par la configuration centralisée.
     * Remplie avant le lancement du planificateur, puis lue et modifiée par son seul fil.
     */
    private List<IncomingStore.Recovered> waiting = List.of();
    /**
     * Vrai entre la fin de {@link #start()} et le début de {@link #stop()}. Les dépôts STOW-RS arrivent par le serveur
     * web, qui démarre avant l'entrée DICOM et s'arrête après elle : hors de cette fenêtre, ils sont refusés (à
     * réessayer), sans quoi ils écriraient dans un dossier de réception pas encore prêt ou déjà fermé.
     */
    private volatile boolean accepting;
    /** Dépôts STOW-RS en cours (verrou partagé), attendus par {@link #stop()} (verrou exclusif). */
    private final ReentrantReadWriteLock stowGate = new ReentrantReadWriteLock();

    public DicomStoreScp(DicomInputConfig config, StudyListener listener) {
        this(config, listener, Clock.systemUTC());
    }

    DicomStoreScp(DicomInputConfig config, StudyListener listener, Clock clock) {
        this.config = config;
        this.store = new IncomingStore(config.storageDir());
        this.assembler = new StudyAssembler(clock, config.studyIdleTimeout(), listener);
        this.disk = new DiskGuard(store.root(), config.minFreeSpace());
        this.intake = new InstanceIntake(store, assembler);
    }

    // --- Réglages ---

    /** Fixe les limites ; à appeler avant {@link #start()}. */
    public void limits(Limits limits) {
        this.sources = SourceFilter.of(Objects.requireNonNull(limits).allowedSources());
        this.limits = limits;
    }

    /**
     * Sources, AET appelés et routes fixés par la configuration centralisée, relus à chaque association et instance :
     * un changement s'applique sans redémarrage. Vide : l'entrée refuse tout.
     */
    public void central(Supplier<Optional<CentralInput>> input) {
        this.central = Objects.requireNonNull(input);
    }

    /** Fixe l'attente maximale de {@link #stop()} (tests). */
    void stopTimeout(Duration timeout) {
        this.stopTimeout = Objects.requireNonNull(timeout);
    }

    /** Remplace la mesure de l'espace disque et l'intervalle de contrôle (tests). */
    void space(DiskGuard.SpaceProbe probe, long checkInterval) {
        disk.space(probe, checkInterval);
    }

    // --- Cycle de vie ---

    /** Reprend les études en attente sur le disque, puis ouvre le port DICOM. */
    public synchronized void start() throws IOException {
        if (executor != null) {
            return;
        }
        store.initialize();
        resumePending();

        // Appareil neuf à chaque démarrage : un redémarrage ne doit pas cumuler connexions et AE.
        device = new Device("imagunity-box");
        Connection connection = new Connection();
        connection.setPort(config.port());
        if (config.bindAddress() != null) {
            connection.setBindAddress(config.bindAddress());
        }
        // Un poste qui ouvre des connexions sans rien envoyer, ou des associations sans fin, ne bloque pas l'entrée.
        connection.setRequestTimeout(millis(limits.requestTimeout()));
        connection.setIdleTimeout(millis(limits.idleTimeout()));
        connection.setReleaseTimeout(10_000);
        ApplicationEntity ae = new ApplicationEntity("*");
        ae.setAssociationAcceptor(true);
        ae.addConnection(connection);
        ae.addTransferCapability(new TransferCapability(null, "*", TransferCapability.Role.SCP, "*"));
        device.addConnection(connection);
        device.addApplicationEntity(ae);
        device.setLimitOpenAssociations(limits.maxAssociations());

        DicomServiceRegistry services = new DicomServiceRegistry();
        services.addDicomService(new BasicCEchoSCP());
        services.addDicomService(new StoreService());
        device.setDimseRQHandler(services);
        device.setAssociationHandler(new AccessControl());

        executor = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("dicom-scheduler").factory());
        device.setExecutor(executor);
        device.setScheduledExecutor(scheduler);
        try {
            device.bindConnections();
        } catch (IOException | GeneralSecurityException e) {
            stop(); // libère les fils d'exécution : un nouvel essai de démarrage reste possible
            throw e instanceof IOException io ? io : new IOException("Ouverture du port DICOM impossible", e);
        }
        long period = Math.max(100, Math.min(1000, config.studyIdleTimeout().toMillis() / 4));
        scheduler.scheduleWithFixedDelay(this::tick, period, period, TimeUnit.MILLISECONDS);
        LOG.log(Level.INFO, central.get().isPresent() ? "Entrée DICOM ouverte sur le port {0}"
                : "Entrée DICOM ouverte sur le port {0}, fermée à tous tant que la configuration centrale ne la décrit "
                + "pas", config.port());
        accepting = true; // dossier de réception prêt : les dépôts STOW-RS sont admis
    }

    /**
     * Rattache à leur étude les instances restées sur le disque. Celles dont l'AET appelé n'est pas accepté attendent
     * que la configuration centralisée le décrive ({@link #resumeWaiting()}). Une instance rangée sans partenaire
     * (ancienne version de la box, quand la configuration locale le donnait) est ignorée.
     */
    private void resumePending() throws IOException {
        List<IncomingStore.Recovered> found = new ArrayList<>();
        int withoutPartner = 0;
        for (IncomingStore.Recovered r : store.recover()) {
            if (r.destination() == null) {
                withoutPartner++;
            } else {
                found.add(r);
            }
        }
        if (withoutPartner > 0) {
            LOG.log(Level.WARNING, "{0} instance(s) en attente sans partenaire (ancienne version) : ignorée(s)",
                    withoutPartner);
        }
        waiting = resume(found);
        Map<String, Integer> byAet = new TreeMap<>();
        waiting.forEach(r -> byAet.merge(r.calledAet(), 1, Integer::sum));
        byAet.forEach((aet, count) -> LOG.log(Level.WARNING, "{0} instance(s) en attente pour la destination {1}, que "
                + "la configuration centrale ne décrit pas : reprise(s) dès qu''elle la décrira", count, aet));
    }

    /** Tâche périodique : reprend les instances devenues acceptées, puis signale les études complètes. */
    private void tick() {
        try {
            resumeWaiting();
        } catch (RuntimeException e) {
            // Une exception sortie d'ici arrêterait la tâche périodique, et avec elle le signalement des études.
            LOG.log(Level.ERROR, "Reprise des instances en attente en échec, nouvel essai à suivre", e);
        }
        assembler.flushIdle();
    }

    /** Reprend les instances en attente dont la configuration centralisée accepte désormais l'AET appelé. */
    private void resumeWaiting() {
        if (!waiting.isEmpty()) {
            waiting = resume(waiting);
        }
    }

    /**
     * Rattache à leur étude les instances dont l'AET appelé est accepté.
     *
     * @return les autres, à garder en attente
     */
    private List<IncomingStore.Recovered> resume(List<IncomingStore.Recovered> instances) {
        Optional<CentralInput> c = central.get();
        List<IncomingStore.Recovered> refused = new ArrayList<>();
        int resumed = 0;
        for (IncomingStore.Recovered r : instances) {
            if (!knownCalledAet(c, r.calledAet())) {
                refused.add(r);
            } else if (Files.exists(r.instance().file())) {
                assembler.resume(r.calledAet(), r.destination(), r.studyInstanceUid(), r.instance());
                resumed++;
            }
        }
        if (resumed > 0) {
            LOG.log(Level.INFO, "{0} instance(s) en attente reprise(s) ; {1} étude(s) en cours", resumed,
                    assembler.pendingStudies());
        }
        return refused;
    }

    /** Vrai si l'entrée DICOM est démarrée : les dépôts STOW-RS sont admis. */
    public boolean accepting() {
        return accepting;
    }

    /**
     * Ferme le port DICOM. Les études en cours restent sur le disque et seront reprises au démarrage.
     *
     * <p>Les nouveaux dépôts STOW-RS sont refusés (à réessayer), ceux en cours attendus ; les réceptions C-STORE en
     * cours sont interrompues, puis attendues. L'attente dure au plus {@link #stopTimeout(Duration) le délai d'arrêt} :
     * au retour, plus rien n'écrit dans le dossier de réception (sauf dépassement du délai, signalé dans le journal).
     */
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        accepting = false; // plus de nouveau dépôt STOW-RS
        awaitStowDeposits();
        device.unbindConnections();
        scheduler.shutdownNow();
        executor.shutdownNow();
        awaitTermination(executor, scheduler);
        executor = null;
        scheduler = null;
        LOG.log(Level.INFO, "Entrée DICOM fermée");
    }

    /** Attend la fin des dépôts STOW-RS en cours, au plus le délai d'arrêt. */
    private void awaitStowDeposits() {
        try {
            if (stowGate.writeLock().tryLock(stopTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                stowGate.writeLock().unlock();
            } else {
                LOG.log(Level.WARNING, "Entrée DICOM : des dépôts STOW-RS ne sont pas terminés après {0} ms",
                        stopTimeout.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.log(Level.WARNING, "Entrée DICOM : attente des dépôts STOW-RS interrompue");
        }
    }

    private void awaitTermination(ExecutorService... services) {
        long deadline = System.nanoTime() + stopTimeout.toNanos();
        try {
            for (ExecutorService service : services) {
                if (!service.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    LOG.log(Level.WARNING, "Entrée DICOM : des traitements en cours ne sont pas terminés après {0} ms",
                            stopTimeout.toMillis());
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // l'appelant veut s'arrêter : on n'attend pas davantage
            LOG.log(Level.WARNING, "Entrée DICOM : attente de l'arrêt interrompue");
        }
    }

    @Override
    public void close() {
        stop();
    }

    /** Vrai si la configuration centralisée décrit l'entrée DICOM ; sinon, tout est refusé. */
    public boolean configured() {
        return central.get().isPresent();
    }

    /**
     * Vrai si la configuration centralisée accepte cet AET appelé.
     * Chaque instance reste contrôlée à sa réception : la configuration peut changer entre-temps.
     */
    public boolean knowsDestination(String calledAet) {
        return calledAet != null && knownCalledAet(central.get(), calledAet);
    }

    /** Études en cours de réception (pas encore complètes). */
    public int pendingStudies() {
        return assembler.pendingStudies();
    }

    /** Délai d'inactivité configuré (pour les journaux et la console). */
    public Duration studyIdleTimeout() {
        return config.studyIdleTimeout();
    }

    // --- Réception DICOM (C-STORE) ---

    /**
     * Refuse dès l'association les sources hors des limites, et tout émetteur ou AET appelé que la configuration
     * centralisée n'accepte pas (tout, sans elle).
     */
    private final class AccessControl extends AssociationHandler {

        @Override
        protected AAssociateAC makeAAssociateAC(Association as, AAssociateRQ rq, UserIdentityAC userIdentity)
                throws IOException {
            InetAddress from = as.getSocket().getInetAddress();
            if (!sources.allows(from)) {
                LOG.log(Level.WARNING, "Association refusée : adresse {0} hors des sources admises",
                        from.getHostAddress());
                throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                        AAssociateRJ.REASON_NO_REASON_GIVEN);
            }
            Optional<CentralInput> c = central.get();
            if (c.isEmpty()) {
                LOG.log(Level.WARNING, "Association refusée : entrée DICOM pas encore décrite par la configuration "
                        + "centrale (émetteur {0}, depuis {1})", printable(rq.getCallingAET()), from.getHostAddress());
                throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_TRANSIENT, AAssociateRJ.SOURCE_SERVICE_USER,
                        AAssociateRJ.REASON_NO_REASON_GIVEN);
            }
            if (!callingAllowed(c, rq.getCallingAET(), from)) {
                LOG.log(Level.WARNING, "Association refusée : émetteur {0} non autorisé (depuis {1})",
                        printable(rq.getCallingAET()), from.getHostAddress());
                throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                        AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED);
            }
            if (!knownCalledAet(c, rq.getCalledAET())) {
                LOG.log(Level.WARNING, "Association refusée : destination {0} inconnue (émetteur {1})",
                        printable(rq.getCalledAET()), printable(rq.getCallingAET()));
                throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                        AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED);
            }
            return super.makeAAssociateAC(as, rq, userIdentity);
        }
    }

    /** Réception C-STORE : écriture sur disque, puis traitement de l'instance. */
    private final class StoreService extends BasicCStoreSCP {

        StoreService() {
            super("*");
        }

        @Override
        protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
                             Attributes rsp) throws IOException {
            Optional<CentralInput> c = central.get();
            String calledAet = as.getCalledAET().trim();
            if (!knownCalledAet(c, calledAet)) {
                throw new DicomServiceException(Status.ProcessingFailure, "Destination inconnue");
            }
            String cuid = rq.getString(Tag.AffectedSOPClassUID);
            String iuid = rq.getString(Tag.AffectedSOPInstanceUID);
            String tsuid = pc.getTransferSyntax();
            if (!DicomUids.isValid(cuid) || !DicomUids.isValid(iuid) || !DicomUids.isValid(tsuid)) {
                throw new DicomServiceException(Status.CannotUnderstand, "UID de commande invalide");
            }
            disk.requireFreeSpace();
            Path temp = store.newTempFile();
            try {
                try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(temp));
                     DicomOutputStream out = new DicomOutputStream(os, UID.ExplicitVRLittleEndian)) {
                    out.writeFileMetaInformation(as.createFileMetaInformation(iuid, cuid, tsuid));
                    data.copyTo(disk.limit(out, limits.maxInstanceSize()));
                }
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(temp);
                if (e instanceof DicomServiceException refused) {
                    throw refused; // espace disque insuffisant en cours de réception : statut gardé
                }
                LOG.log(Level.ERROR, "Échec de la réception d'une instance", e);
                throw new DicomServiceException(Status.ProcessingFailure, e);
            }
            intake.accept(c.orElseThrow(), as.getCallingAET(), calledAet, temp, cuid, iuid, tsuid, null);
        }
    }

    // --- Réception DICOMweb (STOW-RS) ---

    /**
     * Instance reçue par STOW-RS (DICOMweb) : même traitement qu'une instance reçue par C-STORE (contrôles, routage,
     * rattachement à l'étude), à partir d'un fichier DICOM Part 10.
     *
     * @param source    émetteur, pour les journaux et le suivi (par exemple {@code dicomweb:pacs})
     * @param calledAet destination DICOM désignée par l'URL (route fixe ou destination de routage)
     * @param studyUid  étude imposée par l'URL, ou {@code null}
     * @return l'instance acceptée
     * @throws Refused si l'instance est refusée ; son statut DICOM donne la cause
     */
    public Accepted storePart10(String source, String calledAet, InputStream part10, String studyUid)
            throws Refused {
        // Verrou partagé : l'arrêt attend la fin de ce dépôt. Pris pendant l'arrêt, ou entrée non démarrée : refus.
        if (!stowGate.readLock().tryLock()) {
            throw notAccepting();
        }
        try {
            if (!accepting) {
                throw notAccepting();
            }
            return storeStarted(source, calledAet, part10, studyUid);
        } finally {
            stowGate.readLock().unlock();
        }
    }

    private static Refused notAccepting() {
        return new Refused(Status.OutOfResources, "Entrée DICOM non démarrée (démarrage ou arrêt de la box) : "
                + "réessayer dans quelques instants", null, null);
    }

    private Accepted storeStarted(String source, String calledAet, InputStream part10, String studyUid)
            throws Refused {
        Optional<CentralInput> c = central.get();
        if (c.isEmpty()) {
            throw new Refused(Status.OutOfResources, "Entrée DICOM pas encore décrite par la configuration centrale : "
                    + "réessayer plus tard", null, null);
        }
        if (calledAet == null || !knownCalledAet(c, calledAet)) {
            throw new Refused(Status.ProcessingFailure, "Destination inconnue : " + calledAet, null, null);
        }
        try {
            disk.requireFreeSpace();
        } catch (IOException e) {
            throw new Refused(Status.OutOfResources, e.getMessage(), null, null);
        }
        Path temp = store.newTempFile();
        Attributes fmi;
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                part10.transferTo(disk.limit(out, limits.maxInstanceSize()));
            }
            try (DicomInputStream in = new DicomInputStream(temp.toFile())) {
                fmi = in.readFileMetaInformation();
            }
        } catch (IOException | RuntimeException e) {
            InstanceIntake.deleteQuietly(temp);
            if (e instanceof DicomServiceException refused) {
                throw new Refused(refused.getStatus(), refused.getMessage(), null, null); // espace disque insuffisant
            }
            throw new Refused(Status.CannotUnderstand, "Fichier DICOM illisible : " + e.getMessage(), null, null);
        }
        if (fmi == null) {
            InstanceIntake.deleteQuietly(temp);
            throw new Refused(Status.CannotUnderstand, "Pas un fichier DICOM Part 10 (méta-informations)", null,
                    null);
        }
        String cuid = fmi.getString(Tag.MediaStorageSOPClassUID);
        String iuid = fmi.getString(Tag.MediaStorageSOPInstanceUID);
        String tsuid = fmi.getString(Tag.TransferSyntaxUID);
        if (!DicomUids.isValid(cuid) || !DicomUids.isValid(iuid) || !DicomUids.isValid(tsuid)) {
            InstanceIntake.deleteQuietly(temp);
            throw new Refused(Status.CannotUnderstand, "UID des méta-informations invalide", null, null);
        }
        try {
            return intake.accept(c.get(), source, calledAet.trim(), temp, cuid, iuid, tsuid, studyUid);
        } catch (DicomServiceException e) {
            throw new Refused(e.getStatus(), e.getMessage(), cuid, iuid);
        }
    }

    // --- Contrôles d'accès ---

    /** Émetteur autorisé par la configuration centralisée (aucun, sans elle). */
    private static boolean callingAllowed(Optional<CentralInput> c, String callingAet, InetAddress from) {
        return c.isPresent() && c.get().callingAllowed(callingAet == null ? null : callingAet.trim(), from);
    }

    /** AET appelé accepté par la configuration centralisée (aucun, sans elle). */
    private static boolean knownCalledAet(Optional<CentralInput> c, String calledAet) {
        return c.isPresent() && calledAet != null && c.get().calledKnown(calledAet.trim());
    }

    // --- Outils ---

    /** AET venu du réseau, rendu sûr pour les journaux (pas de retour à la ligne ni de caractère de contrôle). */
    static String printable(String aet) {
        if (aet == null) {
            return null;
        }
        String cleaned = aet.replaceAll("[^\\x20-\\x7E]", "?");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) + "…" : cleaned;
    }

    private static int millis(Duration d) {
        return Math.toIntExact(d.toMillis());
    }
}
