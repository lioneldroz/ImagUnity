package com.imagunity.dicom.input;

import com.imagunity.dicom.DicomFiles;
import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;

/**
 * Dossier de réception des instances.
 *
 * <pre>
 * réception en cours :
 *   &lt;racine&gt;/.tmp/&lt;aléatoire&gt;.part
 * instance reçue :
 *   &lt;racine&gt;/&lt;AET appelé&gt;/&lt;partenaire&gt;/&lt;Study UID&gt;/&lt;Series UID&gt;/
 *       &lt;SOP UID&gt;_&lt;version&gt;.dcm
 * </pre>
 *
 * Cette organisation suffit à reconstituer les études en attente après un redémarrage. Une instance destinée à
 * plusieurs partenaires (routage par règles) y est en un exemplaire par partenaire : chaque transfert supprime les
 * siens. Les instances rangées sans partenaire (versions antérieures) sont encore reconnues, pour être signalées au
 * démarrage, mais ne sont plus reprises ({@link PendingInstances}).
 *
 * <p>Chaque réception a son propre fichier ({@link ReceivedFiles}) : une instance renvoyée par le PACS, peut-être
 * corrigée, ne remplace pas celle qui est en cours d'empaquetage, et n'est pas supprimée avec elle.
 *
 * <p>Une instance rangée est forcée sur le disque, avec les dossiers qui la contiennent, avant que son rangement soit
 * annoncé réussi : le PACS qui reçoit un succès peut l'oublier, elle doit donc survivre à une coupure de courant.
 *
 * <p>Ce qui ne peut pas être lu au démarrage (fichier, dossier) est signalé et ignoré : la box démarre quand même.
 */
final class IncomingStore {

    private static final System.Logger LOG = System.getLogger(IncomingStore.class.getName());
    private static final String TEMP_DIR = ".tmp";
    /** Profondeur d'une instance sous la racine : AET, partenaire, étude, série, fichier. */
    private static final int DEPTH = 5;
    /** Profondeur d'une instance rangée sans partenaire (versions antérieures). */
    private static final int LEGACY_DEPTH = 4;

    /**
     * Instance retrouvée sur le disque au démarrage.
     *
     * @param destination partenaire, ou {@code null} pour une instance rangée par une version antérieure
     */
    record Recovered(String calledAet, String destination, String studyInstanceUid, ReceivedInstance instance) {
    }

    /** Emplacement d'une instance rangée, lu dans son chemin sous la racine. */
    private record Location(String calledAet, String destination, String studyUid, String seriesUid,
                            String sopInstanceUid) {

        /** @return vide si ce chemin n'est pas celui d'une instance rangée */
        static Optional<Location> of(Path relative) {
            int depth = relative.getNameCount();
            String fileName = relative.getFileName().toString();
            if (!fileName.endsWith(ReceivedFiles.SUFFIX) || (depth != DEPTH && depth != LEGACY_DEPTH)
                    || name(relative, 0).equals(TEMP_DIR)) {
                return Optional.empty();
            }
            String sopInstanceUid = ReceivedFiles.sopInstanceUid(relative);
            return Optional.of(depth == DEPTH
                    ? new Location(name(relative, 0), name(relative, 1), name(relative, 2), name(relative, 3),
                            sopInstanceUid)
                    : new Location(name(relative, 0), null, name(relative, 1), name(relative, 2), sopInstanceUid));
        }

        private static String name(Path path, int index) {
            return path.getName(index).toString();
        }
    }

    /** Essais de mise en place d'un fichier ; le ménage ne supprime un dossier qu'une fois par étude. */
    private static final int PLACEMENT_ATTEMPTS = 10;

    private final Path root;
    private final DurableFiles.Flusher flusher;
    /** Dernière version attribuée ou retrouvée sur le disque. */
    private final AtomicLong lastVersion = new AtomicLong();

    IncomingStore(Path root) {
        this(root, DurableFiles::force);
    }

    IncomingStore(Path root, DurableFiles.Flusher flusher) {
        this.root = root.toAbsolutePath().normalize();
        this.flusher = flusher;
    }

    Path root() {
        return root;
    }

    /** Crée les dossiers et supprime les réceptions interrompues. */
    void initialize() throws IOException {
        Path temp = root.resolve(TEMP_DIR);
        Files.createDirectories(temp);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(temp)) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    LOG.log(Level.WARNING, "Dossier inattendu dans le dossier des réceptions en cours, "
                            + "laissé en place : " + entry);
                } else {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    /** Fichier d'une nouvelle réception, dans le dossier créé par {@link #initialize()}. */
    Path newTempFile() {
        return root.resolve(TEMP_DIR).resolve(UUID.randomUUID() + ".part");
    }

    /**
     * Emplacement définitif d'une nouvelle réception, jamais encore utilisé ; les UID doivent avoir été validés par
     * {@link com.imagunity.domain.exam.DicomUids}.
     */
    Path finalPath(String calledAet, String destination, String studyUid, String seriesUid, String sopInstanceUid) {
        Path path = root.resolve(calledAet).resolve(destination).resolve(studyUid).resolve(seriesUid)
                .resolve(ReceivedFiles.name(sopInstanceUid, nextVersion())).normalize();
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("Chemin hors du dossier de réception");
        }
        return path;
    }

    /** Version suivante : l'heure, et toujours plus que la précédente, même si l'horloge recule. */
    private long nextVersion() {
        return lastVersion.updateAndGet(last -> Math.max(last + 1, System.currentTimeMillis()));
    }

    /** Copie une instance reçue vers l'emplacement d'un autre partenaire (lien physique si possible). */
    void copy(Path source, Path target) throws IOException {
        inDirectory(target, () -> {
            try {
                Files.createLink(target, source);
            } catch (IOException | UnsupportedOperationException e) {
                Files.copy(source, target);
                flusher.force(target);
            }
        });
        forceDirectories(target);
    }

    /**
     * Déplace atomiquement une réception terminée à son emplacement définitif. Au retour, l'instance est sur le disque.
     */
    void commit(Path temp, Path target) throws IOException {
        // Contenu forcé avant la mise en place : une coupure pourrait sinon laisser un fichier vide sous ce nom.
        flusher.force(temp);
        inDirectory(target, () -> Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE));
        forceDirectories(target);
    }

    /** Mise en place d'un fichier. */
    @FunctionalInterface
    interface Placement {
        void run() throws IOException;
    }

    /**
     * Crée le dossier de {@code target}, puis y met le fichier. Le ménage d'une étude déjà empaquetée supprime les
     * dossiers vides : il peut retirer celui-ci entre les deux, auquel cas tout est repris.
     */
    static void inDirectory(Path target, Placement placement) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.createDirectories(target.getParent());
                placement.run();
                return;
            } catch (NoSuchFileException | FileAlreadyExistsException e) {
                // FileAlreadyExistsException : dossier présent à sa création, disparu juste après.
                if (attempt == PLACEMENT_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    /**
     * Force les dossiers d'une instance, de sa série à la racine. Tous, même s'ils existaient : une réception
     * simultanée a pu les créer sans les avoir encore forcés.
     */
    private void forceDirectories(Path target) throws IOException {
        DurableFiles.forceDirectories(target.getParent(), root, flusher);
    }

    /** Retrouve les instances reçues mais pas encore prises en charge, toutes leurs versions comprises. */
    List<Recovered> recover() throws IOException {
        List<Recovered> recovered = new ArrayList<>();
        Path temp = root.resolve(TEMP_DIR);
        Files.walkFileTree(root, Set.of(), DEPTH, new SimpleFileVisitor<>() {

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return dir.equals(temp) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) {
                    Path relative = root.relativize(file);
                    Location.of(relative).ifPresent(location -> {
                        lastVersion.accumulateAndGet(ReceivedFiles.version(file), Math::max);
                        try {
                            recovered.add(read(location, file));
                        } catch (IOException | RuntimeException e) {
                            LOG.log(Level.WARNING, "Instance illisible ignorée à la reprise : " + relative, e);
                        }
                    });
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                LOG.log(Level.WARNING, "Élément illisible ignoré à la reprise : " + file, e);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                if (e != null) {
                    LOG.log(Level.WARNING, "Dossier lu en partie à la reprise : " + dir, e);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return recovered;
    }

    private static Recovered read(Location location, Path file) throws IOException {
        Attributes fmi;
        try (DicomInputStream in = DicomFiles.open(file)) {
            fmi = in.readFileMetaInformation();
        }
        if (fmi == null) {
            throw new IOException("Pas de méta-informations DICOM");
        }
        ReceivedInstance instance = new ReceivedInstance(fmi.getString(Tag.MediaStorageSOPClassUID),
                location.sopInstanceUid(), location.seriesUid(), fmi.getString(Tag.TransferSyntaxUID), file,
                Files.size(file));
        return new Recovered(location.calledAet(), location.destination(), location.studyUid(), instance);
    }
}
