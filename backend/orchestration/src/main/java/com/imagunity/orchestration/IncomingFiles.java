package com.imagunity.orchestration;

import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Ménage du dossier de réception DICOM, une fois les instances empaquetées. */
final class IncomingFiles {

    private static final System.Logger LOG = System.getLogger(IncomingFiles.class.getName());

    private IncomingFiles() {
    }

    /**
     * Supprime les instances reçues (désormais dans les paquets) et leurs versions plus anciennes, puis les dossiers
     * devenus vides. Une version plus ancienne a pu rester après un échec d'empaquetage : reprise au démarrage, elle
     * partirait après la plus récente.
     */
    static void delete(ReceivedStudy study) {
        Set<Path> seriesDirs = new LinkedHashSet<>();
        Set<Path> studyDirs = new LinkedHashSet<>();
        Map<String, Long> versions = new HashMap<>();
        for (ReceivedInstance instance : study.instances()) {
            versions.put(instance.sopInstanceUid(), ReceivedFiles.version(instance.file()));
            LocalFiles.delete(instance.file());
            Path series = instance.file().getParent();
            if (series != null) {
                seriesDirs.add(series);
                if (series.getParent() != null) {
                    studyDirs.add(series.getParent());
                }
            }
        }
        seriesDirs.forEach(dir -> deleteOlderVersions(dir, versions));
        // Les séries d'abord : le dossier d'une étude n'est vide qu'une fois toutes ses séries supprimées.
        List<Path> dirs = new ArrayList<>(seriesDirs);
        dirs.addAll(studyDirs);
        for (Path dir : dirs) {
            try {
                Files.delete(dir);
            } catch (DirectoryNotEmptyException | NoSuchFileException e) {
                // encore utilisé par une autre étude ou série, ou déjà supprimé
            } catch (IOException e) {
                LOG.log(Level.DEBUG, "Dossier de réception non supprimé : " + dir, e);
            }
        }
    }

    /** Supprime d'une série les fichiers plus anciens que ces versions, par SOP Instance UID. */
    private static void deleteOlderVersions(Path series, Map<String, Long> versions) {
        try (Stream<Path> files = Files.list(series)) {
            for (Path file : files.toList()) {
                Long version = versions.get(ReceivedFiles.sopInstanceUid(file));
                if (version != null && ReceivedFiles.version(file) < version) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (NoSuchFileException e) {
            // dossier déjà supprimé
        } catch (IOException | UncheckedIOException e) {
            LOG.log(Level.WARNING, "Anciennes versions non supprimées : " + series, e);
        }
    }
}
