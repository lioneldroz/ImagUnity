package com.imagunity.transport.iu;

import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.relay.Retry;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Morceaux perdus par un relais après la fin d'un envoi (disque en panne, site central restauré : la base annonce des
 * morceaux que le stockage n'a plus). Le destinataire les attendrait jusqu'à leur expiration. Tant qu'un fichier envoyé
 * n'est pas retiré, l'état de ses morceaux est demandé au relais de temps en temps, et ceux qu'il a perdus sont
 * renvoyés à la même place : le destinataire, qui les attend, n'a rien à refaire.
 *
 * <p>Un morceau que le relais ne connaît plus a été retiré par le destinataire, ou oublié avec la base du relais : il
 * n'y a rien à renvoyer.
 */
final class LostChunks {

    private static final System.Logger LOG = System.getLogger(LostChunks.class.getName());
    /** Délai après la fin de l'envoi, puis entre deux demandes : d'ordinaire, tout est retiré avant. */
    static final Duration EVERY = Duration.ofMinutes(5);

    /** Renvoi d'un fichier, sur le fil et avec la place d'un envoi. */
    interface Resender {

        void resend(IuStore.Outgoing outgoing, List<IuFileUploader.UploadState> lost);
    }

    private final IuStore store;
    private final Function<IuFileUploader.UploadState, Optional<IuFileUploader>> uploaders;
    private final Resender resender;
    private final Clock clock;
    /** Fichiers envoyés et pas encore retirés, et leur prochaine vérification. */
    private final Map<Long, Instant> watched = new ConcurrentHashMap<>();
    private Duration every = EVERY;

    /** @param uploaders envoyeur du relais d'une copie, sans nouvel essai ; vide si ce relais n'est plus configuré */
    LostChunks(IuStore store, Function<IuFileUploader.UploadState, Optional<IuFileUploader>> uploaders,
               Resender resender, Clock clock) {
        this.store = store;
        this.uploaders = uploaders;
        this.resender = resender;
        this.clock = clock;
    }

    /** Fichier entièrement envoyé : à vérifier plus tard. */
    void watch(long fileId) {
        watched.put(fileId, clock.instant().plus(every));
    }

    /** Fichier retiré, ou en échec. */
    void forget(long fileId) {
        watched.remove(fileId);
    }

    /** Fichiers encore surveillés. */
    Set<Long> watched() {
        return Set.copyOf(watched.keySet());
    }

    /** Vérifie les fichiers dont c'est l'heure. */
    void check() {
        Instant now = clock.instant();
        for (Map.Entry<Long, Instant> entry : Map.copyOf(watched).entrySet()) {
            if (Thread.currentThread().isInterrupted()) {
                return; // arrêt de la box
            }
            if (!entry.getValue().isAfter(now)) {
                check(entry.getKey());
            }
        }
    }

    /** Vérifie ce fichier et renvoie ce que ses relais ont perdu ; oublié s'il n'y a plus rien à attendre. */
    void check(long fileId) {
        Optional<IuStore.Outgoing> found = store.outgoing(fileId).filter(o -> o.announced() && o.failure() == null
                && o.state() != null && o.state().expiresAt().isAfter(clock.instant())
                && Files.isRegularFile(Path.of(o.path())));
        if (found.isEmpty()) {
            forget(fileId);
            return;
        }
        boolean awaited = false;
        List<IuFileUploader.UploadState> lost = new ArrayList<>();
        for (IuFileUploader.UploadState copy : found.get().all()) {
            Optional<IuFileUploader> uploader = uploaders.apply(copy);
            if (uploader.isEmpty()) {
                continue;
            }
            try {
                IuFileUploader.Remaining remaining = uploader.get().remaining(copy);
                awaited |= remaining.awaited() > 0;
                if (!remaining.lost().isEmpty()) {
                    LOG.log(Level.WARNING, "Envoi IU-T {0} : {1} morceau(x) perdu(s) par le relais {2}, à renvoyer",
                            fileId, remaining.lost().size(), copy.relay());
                    lost.add(copy.withLost(remaining.lost()));
                }
            } catch (IOException | TransportException e) { // relais injoignable : à la prochaine vérification
                LOG.log(Level.DEBUG, "Envoi IU-T {0} : morceaux non vérifiés sur {1} : {2}", fileId, copy.relay(),
                        Retry.reason(e));
                awaited = true;
            }
        }
        if (!awaited) {
            forget(fileId);
            return;
        }
        // Sauf s'il a été retiré entre-temps.
        watched.computeIfPresent(fileId, (id, at) -> clock.instant().plus(every));
        if (!lost.isEmpty()) {
            resender.resend(found.get(), lost);
        }
    }

    /** Pour les tests : vérifications plus rapprochées. */
    void every(Duration every) {
        this.every = every;
    }
}
