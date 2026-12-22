package com.imagunity.dicom;

import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Regroupe les instances reçues par étude, par destination DICOM et par partenaire, et signale une étude
 * comme complète quand plus rien n'arrive pendant le délai d'inactivité.
 *
 * <p>Une même instance reçue deux fois (même SOP Instance UID) n'est comptée qu'une fois,
 * la dernière version reçue l'emportant ({@link ReceivedFiles}) ; le fichier de l'autre est supprimé.
 *
 * <p>Une étude dont la prise en charge échoue (base indisponible…) est remise en attente et signalée à nouveau : le
 * PACS, qui a reçu un succès, ne la renverra pas.
 */
final class StudyAssembler {

    private static final System.Logger LOG = System.getLogger(StudyAssembler.class.getName());

    private record Key(String calledAet, String destination, String studyInstanceUid) {
    }

    /** Étude en cours de réception. */
    private static final class Pending {
        /** Émetteurs locaux (sans ordre : {@link ReceivedStudy} ne le conserve pas). */
        final Set<String> callingAets = new HashSet<>();
        final Map<String, ReceivedInstance> instances = new LinkedHashMap<>();
        /** Arrivée de la première instance ; pour une étude reprise après redémarrage, l'heure de la reprise. */
        final Instant first;
        Instant last;

        Pending(Instant now) {
            this(now, now);
        }

        Pending(Instant first, Instant last) {
            this.first = first;
            this.last = last;
        }

        /** Garde la plus récente des versions d'une instance, et supprime le fichier de l'autre. */
        void keepLatest(ReceivedInstance instance) {
            ReceivedInstance other = instances.get(instance.sopInstanceUid());
            if (other != null && ReceivedFiles.version(other.file()) > ReceivedFiles.version(instance.file())) {
                InstanceIntake.deleteQuietly(instance.file());
                return;
            }
            instances.put(instance.sopInstanceUid(), instance);
            if (other != null && !other.file().equals(instance.file())) {
                InstanceIntake.deleteQuietly(other.file());
            }
        }

        ReceivedStudy complete(Key key) {
            return new ReceivedStudy(key.studyInstanceUid(), key.calledAet(), key.destination(), callingAets,
                    List.copyOf(instances.values()), first, last);
        }
    }

    private final Clock clock;
    private final Duration idleTimeout;
    private final StudyListener listener;
    private final Map<Key, Pending> pending = new HashMap<>();

    StudyAssembler(Clock clock, Duration idleTimeout, StudyListener listener) {
        this.clock = clock;
        this.idleTimeout = idleTimeout;
        this.listener = listener;
    }

    /**
     * Ajoute une instance à son étude.
     *
     * @param callingAet émetteur local, ou {@code null} pour une instance reprise après redémarrage
     */
    synchronized void add(String calledAet, String destination, String callingAet,
                          String studyInstanceUid, ReceivedInstance instance) {
        Instant now = clock.instant();
        Pending study = pending.computeIfAbsent(new Key(calledAet, destination, studyInstanceUid),
                k -> new Pending(now));
        study.keepLatest(instance);
        if (callingAet != null) {
            study.callingAets.add(callingAet);
        }
        study.last = now;
    }

    /**
     * Ajoute une instance retrouvée sur le disque. Une version reçue entre-temps, plus récente, est gardée.
     */
    synchronized void resume(String calledAet, String destination, String studyInstanceUid,
                             ReceivedInstance instance) {
        Instant now = clock.instant();
        Pending study = pending.computeIfAbsent(new Key(calledAet, destination, studyInstanceUid),
                k -> new Pending(now));
        study.keepLatest(instance);
        study.last = now;
    }

    /** Signale les études inactives depuis plus que le délai ; à appeler périodiquement. */
    void flushIdle() {
        List<ReceivedStudy> completed = new ArrayList<>();
        synchronized (this) {
            Instant limit = clock.instant().minus(idleTimeout);
            for (Iterator<Map.Entry<Key, Pending>> it = pending.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Key, Pending> entry = it.next();
                if (!entry.getValue().last.isAfter(limit)) {
                    it.remove();
                    completed.add(entry.getValue().complete(entry.getKey()));
                }
            }
        }
        // Hors verrou : le consommateur peut prendre du temps sans bloquer la réception.
        for (ReceivedStudy study : completed) {
            LOG.log(Level.INFO, "Étude complète pour {0} via {1} : {2} instance(s), {3} série(s), {4} octets",
                    study.destination(), study.calledAet(), study.instances().size(), study.seriesCount(),
                    study.totalSize());
            CompletionStage<?> handled;
            try {
                handled = listener.studyReceived(study);
            } catch (RuntimeException e) {
                handled = CompletableFuture.failedFuture(e);
            }
            handled.whenComplete((done, failure) -> {
                if (failure != null) {
                    retryLater(study, failure);
                }
            });
        }
    }

    /**
     * Remet en attente une étude dont la prise en charge a échoué : signalée à nouveau après le délai d'inactivité,
     * avec les instances reçues entre-temps (plus récentes, elles l'emportent). Les fichiers disparus ont été pris en
     * charge avant l'échec : ils ne sont pas repris.
     */
    private void retryLater(ReceivedStudy study, Throwable failure) {
        List<ReceivedInstance> remaining = study.instances().stream().filter(i -> Files.exists(i.file())).toList();
        LOG.log(Level.ERROR, "La prise en charge d'une étude reçue a échoué : " + remaining.size()
                + " instance(s) remise(s) en attente", failure);
        if (remaining.isEmpty()) {
            return;
        }
        synchronized (this) {
            Pending again = pending.computeIfAbsent(
                    new Key(study.calledAet(), study.destination(), study.studyInstanceUid()),
                    k -> new Pending(study.firstReceivedAt(), clock.instant()));
            remaining.forEach(again::keepLatest);
            again.callingAets.addAll(study.callingAets());
        }
    }

    synchronized int pendingStudies() {
        return pending.size();
    }
}
