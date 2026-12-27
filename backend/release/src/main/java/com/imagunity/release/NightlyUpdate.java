package com.imagunity.release;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Duration;

/**
 * Mise à jour automatique, lancée par imagunity-box-maj.timer sous le compte imagunity-maj (aucun root) : télécharge et
 * vérifie une version plus récente (serveur, ou dépôt manuel), sans l'exécuter. S'il y en a une, redémarre la box, qui
 * la revérifie au démarrage ({@code choisir}) et la met à l'essai. Le verdict revient à {@link TrialWatch}.
 *
 * <p>Un nouveau lanceur passe avant une nouvelle version de la box, et jamais la même nuit : en cas de panne, on sait
 * lequel est en cause.
 *
 * <p>Le redémarrage attend la fin des réceptions DICOM en cours. Un transfert en cours reprend après lui, au morceau
 * près.
 */
final class NightlyUpdate {

    /** Vérifications de suite sans réception avant de redémarrer (une minute), et essais laissés à la box pour répondre. */
    private static final int CHECKS = 12;

    /** Recherche d'une version plus récente. */
    interface Search {

        Found search() throws IOException;
    }

    /**
     * Résultat de la recherche.
     *
     * @param newer    une version est prête : redémarrer la box
     * @param sequence son numéro, ou celui de la version en marche
     * @param launcher c'est un lanceur, essayé au redémarrage de la box ({@link Bootstrap}), qui garde sa version
     */
    record Found(boolean newer, long sequence, boolean launcher) {

        String label() {
            return (launcher ? "Lanceur n° " : "Version n° ") + sequence;
        }
    }

    private final BoxMachine machine;
    private final Search search;
    private final Duration quiet;
    private final Duration pause;
    private final PrintStream out;
    private final PrintStream err;

    /**
     * @param quiet attente maximale d'un moment calme ; zéro : ne pas attendre
     * @param pause entre deux vérifications
     */
    NightlyUpdate(BoxMachine machine, Search search, Duration quiet, Duration pause, PrintStream out,
                  PrintStream err) {
        this.machine = machine;
        this.search = search;
        this.quiet = quiet;
        this.pause = pause;
        this.out = out;
        this.err = err;
    }

    /** @return code de sortie : 0, ou 1 si le site doit être alerté */
    int run() throws IOException {
        Found found = search.search();
        if (!found.newer()) {
            return checkTheBox(found.sequence());
        }
        out.println("Nouvelle mise à jour prête : " + found.label());
        awaitAQuietMoment();
        out.println("Redémarrage de la box");
        machine.restart();
        out.println(found.label() + " à l'essai ; verdict dans journalctl -u imagunity-box-essai");
        return 0;
    }

    /** Une box à jour mais en panne ne passe pas inaperçue : l'échec de cette commande la signale chaque nuit. */
    private int checkTheBox(long sequence) throws IOException {
        for (int i = 0; i < CHECKS; i++) {
            if (machine.answers()) {
                out.println("Box à jour (n° " + sequence + "), en bonne santé");
                return 0;
            }
            if (machine.stopped()) {
                out.println("Box à jour (n° " + sequence + "), arrêtée");
                return 0;
            }
            machine.pause(pause);
        }
        err.println("Box à jour (n° " + sequence + "), mais elle ne répond pas : voir journalctl -u imagunity-box");
        return 1;
    }

    /**
     * Une minute sans réception, pour ne pas couper un examen entre deux envois. Le délai passé, redémarre quand même :
     * l'appareil devra renvoyer ce qui a été coupé.
     */
    private void awaitAQuietMoment() throws IOException {
        Duration since = machine.uptime();
        int calm = 0;
        boolean announced = false;
        while (machine.uptime().minus(since).compareTo(quiet) < 0) {
            int open = machine.receptions();
            calm = open == 0 ? calm + 1 : 0;
            if (calm >= CHECKS) {
                return;
            }
            if (open > 0 && !announced) {
                out.println("Réception DICOM en cours (" + open + ") : redémarrage retardé, " + quiet.toSeconds()
                        + " s au plus");
                announced = true;
            }
            machine.pause(pause);
        }
        if (quiet.isPositive()) {
            err.println("Pas de moment calme en " + quiet.toSeconds() + " s : redémarrage sans attendre davantage");
        }
    }
}
