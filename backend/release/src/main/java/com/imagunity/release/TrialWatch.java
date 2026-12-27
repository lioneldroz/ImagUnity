package com.imagunity.release;

import com.imagunity.crypto.TrustException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Surveille chaque démarrage de la box (imagunity-box-essai.service, compte imagunity-maj, aucun root) et rend le
 * verdict sur une version à l'essai :
 * <ul>
 *   <li>la box répond à six vérifications de suite (30 secondes) : version confirmée, plus de retour possible ;</li>
 *   <li>elle ne répond pas dans le délai : version écartée, et box redémarrée sur la précédente, avec sa base d'avant
 *       l'essai (demarrer.sh).</li>
 * </ul>
 * Hors essai, une box qui ne répond pas est seulement signalée. Un échec de cette commande déclenche l'alerte du site.
 */
final class TrialWatch {

    private static final int ANSWERS = 6;
    private static final int STOPS = 3;
    private static final int CONFIRMATIONS = 3;

    /** Verdict sur une version. */
    interface Verdict {

        void confirm(long sequence) throws IOException;

        void reject(long sequence) throws IOException;
    }

    private enum End { ANSWERS, SILENT, STOPPED }

    /**
     * Version démarrée et version confirmée, d'après {@code choisir}.
     *
     * @param sequence  numéro de la version démarrée ; 0 s'il est inconnu
     * @param confirmed numéro de la dernière version confirmée : inférieur pendant un essai
     */
    private record Started(long sequence, long confirmed) {

        boolean onTrial() {
            return sequence > confirmed;
        }
    }

    private final BoxMachine machine;
    private final Verdict verdict;
    private final Path choice;
    private final Path reported;
    private final Duration limit;
    private final Duration pause;
    private final PrintStream out;
    private final PrintStream err;
    private Started started = new Started(0, 0);

    /**
     * @param choice   fichier écrit par {@code choisir}
     * @param reported marque l'alerte déjà donnée, d'un démarrage de la box au suivant
     * @param limit    délai pour que la box réponde
     * @param pause    entre deux vérifications
     */
    TrialWatch(BoxMachine machine, Verdict verdict, Path choice, Path reported, Duration limit, Duration pause,
               PrintStream out, PrintStream err) {
        this.machine = machine;
        this.verdict = verdict;
        this.choice = choice;
        this.reported = reported;
        this.limit = limit;
        this.pause = pause;
        this.out = out;
        this.err = err;
    }

    /** @return code de sortie : 0, ou 1 si le site doit être alerté */
    int run() throws IOException {
        return switch (await()) {
            case STOPPED -> {
                out.println("Box arrêtée : surveillance terminée, sans verdict");
                yield 0;
            }
            case ANSWERS -> healthy();
            case SILENT -> started.onTrial() ? backToThePreviousVersion() : reportOnce();
        };
    }

    private int healthy() throws IOException {
        Files.deleteIfExists(reported);
        if (started.onTrial() && !confirmed()) {
            // Pas retenue (disque plein…) : l'essai reste ouvert, et reprendra au prochain démarrage.
            err.println("Version n° " + started.sequence() + " en bonne santé, mais non retenue");
            return 1;
        }
        out.println("Box en bonne santé sur la version n° " + started.sequence());
        return 0;
    }

    private boolean confirmed() {
        for (int left = CONFIRMATIONS - 1; left >= 0; left--) {
            try {
                verdict.confirm(started.sequence());
                return true;
            } catch (ReleaseException | TrustException | IOException e) {
                err.println("Erreur : " + e.getMessage());
                if (left > 0) {
                    machine.pause(pause);
                }
            }
        }
        return false;
    }

    private int backToThePreviousVersion() throws IOException {
        long rejected = started.sequence();
        err.println("La box ne répond pas sur la version n° " + rejected + " : retour à la version précédente");
        verdict.reject(rejected);
        machine.restart();
        if (await() == End.ANSWERS) {
            err.println("Version n° " + rejected + " écartée : box revenue à la version n° " + started.sequence()
                    + ", en bonne santé");
        } else {
            err.println("Version n° " + rejected + " écartée, mais la box ne répond pas non plus sur la version n° "
                    + started.sequence() + " : voir journalctl -u imagunity-box");
        }
        return 1;
    }

    /**
     * Hors essai. systemd relance sans fin une box qui s'arrête aussitôt, donc cette surveillance aussi : une seule
     * alerte, jusqu'à ce que la box réponde de nouveau. La mise à jour de la nuit la rappelle chaque jour.
     */
    private int reportOnce() throws IOException {
        err.println("La box ne répond pas (version n° " + started.sequence() + ") : voir journalctl -u imagunity-box");
        if (Files.exists(reported)) {
            return 0;
        }
        Files.createFile(reported);
        return 1;
    }

    private End await() throws IOException {
        started = read();
        long watched = started.sequence();
        Duration since = machine.uptime();
        int answers = 0;
        int stops = 0;
        while (machine.uptime().minus(since).compareTo(limit) < 0) {
            started = read();
            if (started.sequence() != watched) {
                // Box redémarrée entre-temps sur une autre version : le délai repart pour celle-ci.
                watched = started.sequence();
                since = machine.uptime();
                answers = 0;
            }
            if (machine.answers()) {
                stops = 0;
                if (++answers >= ANSWERS) {
                    return End.ANSWERS;
                }
            } else {
                answers = 0;
                stops = machine.stopped() ? stops + 1 : 0;
                if (stops >= STOPS) {
                    return End.STOPPED;
                }
            }
            machine.pause(pause);
        }
        return End.SILENT;
    }

    private Started read() throws IOException {
        String[] fields;
        try {
            fields = Files.readString(choice, StandardCharsets.UTF_8).strip().split("\t");
        } catch (NoSuchFileException e) {
            fields = new String[0];
        }
        long sequence = number(fields, 2, 0);
        return new Started(sequence, number(fields, 3, sequence));
    }

    private static long number(String[] fields, int index, long byDefault) {
        try {
            return index < fields.length ? Long.parseUnsignedLong(fields[index]) : byDefault;
        } catch (NumberFormatException e) {
            return byDefault;
        }
    }
}
