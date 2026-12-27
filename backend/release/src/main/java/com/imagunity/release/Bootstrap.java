package com.imagunity.release;

import com.imagunity.release.LauncherStore.Launcher;
import com.imagunity.release.LauncherStore.Selection;
import com.imagunity.release.LauncherStore.Trial;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Amorce : exécute chaque commande des services de la box avec le bon lanceur, et juge un nouveau lanceur. C'est la seule
 * partie figée : elle est à root, et ne change qu'avec {@code installer.sh}. Elle n'a pourtant aucun droit de root.
 *
 * <p><b>Contrat avec un lanceur</b>, à garder d'une version à l'autre : {@code choisir --essai}, {@code surveiller},
 * {@code mettre-a-jour} et {@code interroger [--complet]}, leurs codes de sortie, et les quatre premiers champs de
 * {@code $RUNTIME_DIRECTORY/choix}.
 *
 * <p><b>Essai.</b> Un nouveau lanceur doit apporter trois preuves :
 * <ol>
 *   <li>il choisit la même version de la box que le lanceur en place, et la box répond ;</li>
 *   <li>il mène sa surveillance à terme ;</li>
 *   <li>il lit et vérifie ce que publie le serveur : sans cela, la box ne se mettrait plus jamais à jour.</li>
 * </ol>
 * Sinon il est écarté, et celui en place reprend aussitôt. Un lanceur et une version de la box ne sont jamais essayés
 * ensemble : en cas de panne, on ne saurait pas lequel est en cause.
 */
final class Bootstrap {

    /**
     * Numéro de la base : cette amorce, demarrer.sh, les services systemd, la règle polkit et les comptes, que seul
     * {@code installer.sh} change. À augmenter quand l'un d'eux change au point que les box doivent être réinstallées :
     * le site central montre alors celles qui sont en retard.
     */
    static final int BASE = 1;
    /** Commande tuée, son délai dépassé. */
    static final int TIMEOUT = -1;
    /** Refus prononcé par un lanceur qui fonctionne : par exemple, aucune version signée valide. */
    private static final int REFUSAL = 1;
    private static final int STARTS = 3;
    private static final Duration CHOICE_LIMIT = Duration.ofMinutes(2);
    private static final Duration SERVER_LIMIT = Duration.ofMinutes(15);
    private static final Duration SILENCE = Duration.ofDays(14);
    /** Champs de {@code choix} que deux lanceurs doivent remplir de même : jar, version, numéro, numéro confirmé. */
    private static final int SHARED_FIELDS = 4;

    /** Exécute une commande avec un lanceur. */
    interface Runner {

        /**
         * @param limit au-delà, la commande est tuée ; {@code null} : sans limite
         * @return code de sortie, ou {@link #TIMEOUT}
         */
        int run(Launcher launcher, Duration limit, String... command) throws IOException;
    }

    private final LauncherStore launchers;
    private final Runner runner;
    private final BoxMachine machine;
    private final Path choice;
    private final Duration watchLimit;
    private final boolean hasServer;
    private final Clock clock;
    private final Consumer<String> log;

    /**
     * @param choice     fichier écrit par {@code choisir}
     * @param watchLimit délai laissé à la surveillance d'un lanceur à l'essai
     * @param hasServer  la box a un serveur de mises à jour
     */
    Bootstrap(LauncherStore launchers, Runner runner, BoxMachine machine, Path choice, Duration watchLimit,
              boolean hasServer, Clock clock, Consumer<String> log) {
        this.launchers = launchers;
        this.runner = runner;
        this.machine = machine;
        this.choice = choice;
        this.watchLimit = watchLimit;
        this.hasServer = hasServer;
        this.clock = clock;
        this.log = log;
    }

    // --- Avant chaque démarrage de la box ---

    /**
     * Le lanceur en place choisit d'abord, puis celui à l'essai : si le second échoue, le bon choix est déjà fait, et la
     * box n'attend pas.
     */
    int choose() throws IOException {
        int code = chooseAndTry();
        launchers.announce(BASE, hasServer);
        return code;
    }

    private int chooseAndTry() throws IOException {
        launchers.importDepot();
        Selection selection = launchers.select();
        int code = runner.run(selection.stable(), null, "choisir", "--essai");
        if (code != 0 && code != REFUSAL && !selection.stable().original()) {
            // Lanceur en place qui ne s'exécute plus. Un refus, lui, est respecté : l'ancien lanceur d'origine pourrait
            // accepter ce que le nouveau refuse à raison.
            log.accept("Lanceur " + selection.stable().label() + " en panne (code " + code + ") : lanceur d'origine");
            code = runner.run(new Launcher(0, "d'origine", null), null, "choisir", "--essai");
        }
        if (code != 0 || selection.candidate().isEmpty() || boxOnTrial()) {
            return code;
        }
        String expected = Files.readString(choice, StandardCharsets.UTF_8);
        try {
            tryChoosing(selection.candidate().get(), expected);
        } catch (IOException | RuntimeException e) {
            log.accept("Essai du lanceur interrompu : " + e.getMessage());
            restore(expected);
        }
        return code;
    }

    private void restore(String expected) throws IOException {
        Path temporary = choice.resolveSibling(choice.getFileName() + ".nouveau");
        Files.writeString(temporary, expected, StandardCharsets.UTF_8);
        Files.move(temporary, choice, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void tryChoosing(Launcher candidate, String expected) throws IOException {
        Trial trial = trial(candidate).orElse(new Trial(candidate.sequence(), 0, false, false));
        int starts = trial.starts();
        if (!trial.serves()) {
            if (starts >= STARTS) {
                launchers.reject(candidate, STARTS + " démarrages de la box sans verdict");
                return;
            }
            starts++;
            log.accept("Essai du lanceur " + candidate.label());
        }
        // Inscrit avant d'essayer : une coupure de courant pendant l'essai compte.
        launchers.save(new Trial(candidate.sequence(), starts, false, trial.serves()));
        int code = runner.run(candidate, CHOICE_LIMIT, "choisir", "--essai");
        if (code != 0 || !shared(expected).equals(shared(readChoice()))) {
            restore(expected);
            launchers.reject(candidate, code == 0 ? "il ne choisit pas la même version de la box que le précédent"
                    : "il n'a pas su choisir la version de la box (" + describe(code) + ")");
            return;
        }
        launchers.save(new Trial(candidate.sequence(), starts, true, trial.serves()));
    }

    // --- Après chaque démarrage de la box ---

    int watch() throws IOException {
        int code = watchTheBox();
        launchers.announce(BASE, hasServer);
        Optional<String> report = launchers.takeReport();
        report.ifPresent(log);
        return report.isPresent() ? 1 : code;
    }

    private int watchTheBox() throws IOException {
        Selection selection = launchers.select();
        Optional<Trial> trial = selection.candidate().flatMap(this::trial);
        if (trial.isEmpty() || boxOnTrial()) {
            return runner.run(selection.stable(), null, "surveiller");
        }
        Launcher candidate = selection.candidate().orElseThrow();
        if (!trial.get().chosen()) {
            // Tué avec l'amorce avant la fin du choix (mémoire épuisée, par exemple) : la box n'a pas pu démarrer.
            launchers.reject(candidate, "le choix de la version de la box a été interrompu");
            if (machine.stopped()) {
                machine.restart();
            }
            return runner.run(selection.stable(), null, "surveiller");
        }
        int code = runner.run(candidate, watchLimit, "surveiller");
        boolean answers = machine.answers();
        if (code == 0 && answers) {
            if (!trial.get().serves()) {
                launchers.save(new Trial(candidate.sequence(), trial.get().starts(), true, true));
            }
            proveTheServer(selection.stable(), candidate);
            return 0;
        }
        if (code != TIMEOUT && trial.get().serves()) {
            return code; // la box a déjà répondu avec ce lanceur : c'est elle qui est en panne
        }
        if (code == 0 && machine.stopped()) {
            launchers.save(new Trial(candidate.sequence(), Math.max(0, trial.get().starts() - 1), true, false));
            return 0; // box arrêtée volontairement : pas de verdict
        }
        launchers.reject(candidate, code == TIMEOUT ? "sa surveillance de la box ne se termine pas"
                : "la box ne répond pas, ou sa surveillance a échoué (" + describe(code) + ")");
        if (!answers) {
            machine.restart();
        }
        return runner.run(selection.stable(), null, "surveiller");
    }

    /** Dernière preuve. Si le lanceur en place ne lit pas non plus le serveur, le nouveau n'est pas en cause. */
    private void proveTheServer(Launcher stable, Launcher candidate) throws IOException {
        if (!hasServer || runner.run(candidate, SERVER_LIMIT, "interroger", "--complet") == 0) {
            launchers.confirm(candidate);
            log.accept("Lanceur " + candidate.label() + " confirmé");
        } else if (runner.run(stable, SERVER_LIMIT, "interroger", "--complet") == 0) {
            launchers.reject(candidate, "il ne sait pas lire le serveur de mises à jour, que le précédent lit");
        } else {
            log.accept("Serveur de mises à jour injoignable : lanceur " + candidate.label()
                    + " confirmé plus tard, le précédent reste prêt");
        }
    }

    // --- Chaque nuit ---

    int update() throws IOException {
        Selection selection = launchers.select();
        Optional<Launcher> serving = selection.candidate().filter(c -> trial(c).filter(Trial::serves).isPresent());
        if (serving.isPresent()) {
            proveTheServer(selection.stable(), serving.get());
            selection = launchers.select();
        }
        // Lu avant de redémarrer la box : ensuite, c'est à la surveillance de donner l'alerte.
        Optional<String> report = launchers.takeReport();
        report.ifPresent(log);
        Launcher launcher = selection.stable();
        boolean silent = hasServer && silent(launcher);
        launchers.announce(BASE, hasServer); // avant de redémarrer la box, qui l'annonce aussi de son côté
        int code = runner.run(launcher, null, "mettre-a-jour");
        return silent || report.isPresent() ? 1 : code;
    }

    /** Une box qui marche, mais ne lit plus le serveur depuis longtemps, ne se mettra plus à jour : à signaler. */
    private boolean silent(Launcher launcher) throws IOException {
        Duration since = Duration.between(launchers.lastSearch(), clock.instant());
        if (runner.run(launcher, SERVER_LIMIT, "interroger") == 0) {
            launchers.searched();
            return false;
        }
        if (since.compareTo(SILENCE) <= 0) {
            return false;
        }
        log.accept("Serveur de mises à jour jamais lu depuis " + since.toDays() + " jours : la box ne se met plus à "
                + "jour");
        return true;
    }

    // --- Choix écrit par un lanceur ---

    private Optional<Trial> trial(Launcher candidate) {
        return launchers.trial().filter(t -> t.sequence() == candidate.sequence());
    }

    private String readChoice() throws IOException {
        try {
            return Files.readString(choice, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return "";
        }
    }

    private static List<String> shared(String line) {
        return Arrays.stream(line.strip().split("\t")).limit(SHARED_FIELDS).toList();
    }

    /** Une nouvelle version de la box est à l'essai : son numéro dépasse le numéro confirmé. */
    private boolean boxOnTrial() throws IOException {
        List<String> fields = shared(readChoice());
        return fields.size() == SHARED_FIELDS && !fields.get(2).equals(fields.get(3));
    }

    private static String describe(int code) {
        return code == TIMEOUT ? "délai dépassé" : "code " + code;
    }
}
