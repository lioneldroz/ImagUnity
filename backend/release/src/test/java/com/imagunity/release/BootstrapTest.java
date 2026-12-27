package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Amorce : choix du lanceur, essai d'un nouveau lanceur et retour au précédent. */
class BootstrapTest {

    private static final HybridKeyPair PUBLISHER = HybridKeyPair.generate();
    private static final String CHOICE = "/versions/7/box.jar\t0.7.0\t7\t7\t0\t-\n";

    @TempDir
    Path dir;

    private final List<String> messages = new ArrayList<>();
    /** Commandes exécutées, « numéro du lanceur : commande ». */
    private final List<String> commands = new ArrayList<>();
    /** Code de sortie d'une commande, 0 par défaut. */
    private final Map<String, Integer> codes = new HashMap<>();
    /** Choix écrit par un lanceur, {@link #CHOICE} par défaut. */
    private final Map<Long, String> choices = new HashMap<>();
    private Instant now = Instant.parse("2026-12-27T03:00:00Z");
    private boolean answers = true;
    private boolean stopped;
    private boolean hasServer = true;
    /** Ce qui se passe pendant la mise à jour de la nuit. */
    private Runnable during = () -> { };

    private final BoxMachine machine = new BoxMachine() {
        @Override
        public boolean answers() {
            return answers;
        }

        @Override
        public boolean stopped() {
            return stopped;
        }

        @Override
        public int receptions() {
            return 0;
        }

        @Override
        public void restart() {
            commands.add("redémarrer");
            answers = true;
        }

        @Override
        public Duration uptime() {
            return Duration.ZERO;
        }

        @Override
        public void pause(Duration duration) {
            throw new AssertionError();
        }
    };

    private int run(LauncherStore.Launcher launcher, Duration limit, String... command) {
        String name = launcher.sequence() + ":" + String.join(" ", command);
        commands.add(name);
        int code = codes.getOrDefault(name, 0);
        if (command[0].equals("mettre-a-jour")) {
            during.run();
        }
        if (command[0].equals("choisir") && code == 0) {
            try {
                Files.writeString(dir.resolve("choix"), choices.getOrDefault(launcher.sequence(), CHOICE));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return code;
    }

    private LauncherStore launchers() {
        return new LauncherStore(dir.resolve("maj"), dir.resolve("opt/lanceur.jar"),
                new ReleaseVerifier(PUBLISHER.publicKey(), ReleaseManifest.LAUNCHER), Clock.fixed(now, ZoneOffset.UTC),
                messages::add);
    }

    private Bootstrap bootstrap() {
        return new Bootstrap(launchers(), this::run, machine, dir.resolve("choix"), Duration.ofMinutes(20), hasServer,
                Clock.fixed(now, ZoneOffset.UTC), messages::add);
    }

    /** Lanceur signé, avec son manifeste à côté. */
    private void launcher(Path folder, long sequence, String product) throws IOException {
        Path jar = Files.writeString(Files.createDirectories(folder).resolve("lanceur.jar"), "lanceur " + sequence);
        SignedDocument manifest = new ReleaseManifest(Suite.ID, product, "1." + sequence, sequence,
                new ReleaseManifest.Artifact("lanceur.jar", Files.size(jar), ReleaseVerifier.sha256(jar)), now)
                .sign(PUBLISHER);
        Files.writeString(Path.of(jar + ReleaseStore.MANIFEST_SUFFIX), manifest.toJson());
    }

    private void deposit(long sequence) throws IOException {
        launcher(dir.resolve("maj/lanceur/depot"), sequence, ReleaseManifest.LAUNCHER);
    }

    /** Commandes depuis le dernier appel. */
    private List<String> commands() {
        List<String> copy = List.copyOf(commands);
        commands.clear();
        return copy;
    }

    private long inPlace() throws IOException {
        return launchers().select().stable().sequence();
    }

    private String choice() throws IOException {
        return Files.readString(dir.resolve("choix"));
    }

    @BeforeEach
    void original() throws IOException {
        Files.writeString(Files.createDirectories(dir.resolve("opt")).resolve("lanceur.jar"), "lanceur d'origine");
    }

    /** Le lanceur n° 1 est confirmé. */
    private void firstLauncherConfirmed() throws IOException {
        deposit(1);
        assertThat(bootstrap().choose()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(inPlace()).isEqualTo(1);
        commands.clear();
        messages.clear();
    }

    @Test
    void withoutUpdateTheOriginalLauncherServes() throws IOException {
        assertThat(bootstrap().choose()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(bootstrap().update()).isZero();
        assertThat(commands()).containsExactly("0:choisir --essai", "0:surveiller", "0:interroger", "0:mettre-a-jour");
    }

    @Test
    void aNewLauncherIsConfirmedByItsThreeProofs() throws IOException {
        deposit(1);
        assertThat(bootstrap().choose()).isZero();
        assertThat(commands()).as("le lanceur en place d'abord").containsExactly("0:choisir --essai",
                "1:choisir --essai");
        assertThat(inPlace()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(commands()).containsExactly("1:surveiller", "1:interroger --complet");
        assertThat(inPlace()).isEqualTo(1);

        assertThat(bootstrap().choose()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(bootstrap().update()).isZero();
        assertThat(commands()).containsExactly("1:choisir --essai", "1:surveiller", "1:interroger", "1:mettre-a-jour");
    }

    @Test
    void aLauncherThatCannotChooseGivesWayAtOnce() throws IOException {
        firstLauncherConfirmed();
        long sequence = 1;
        for (int code : new int[] {1, 137, Bootstrap.TIMEOUT}) {
            sequence++;
            deposit(sequence);
            codes.put(sequence + ":choisir --essai", code);
            assertThat(bootstrap().choose()).as("la box démarre").isZero();
            assertThat(choice()).isEqualTo(CHOICE);
            commands.clear();
            assertThat(bootstrap().watch()).as("alerte").isEqualTo(1);
            assertThat(commands()).containsExactly("1:surveiller");
            assertThat(bootstrap().watch()).as("une seule alerte").isZero();
            commands.clear();
        }
        assertThat(inPlace()).isEqualTo(1);
        assertThat(launchers().select().candidate()).as("jamais essayé de nouveau").isEmpty();
    }

    @Test
    void aLauncherThatChoosesAnotherVersionIsRejected() throws IOException {
        deposit(1);
        choices.put(1L, "/versions/6/box.jar\t0.6.0\t6\t6\t0\t-\n");
        assertThat(bootstrap().choose()).isZero();
        assertThat(choice()).as("choix du lanceur en place").isEqualTo(CHOICE);
        assertThat(launchers().select().candidate()).isEmpty();
    }

    @Test
    void newFieldsInTheChoiceAreAllowed() throws IOException {
        deposit(1);
        choices.put(1L, CHOICE.strip() + "\tfutur\n");
        assertThat(bootstrap().choose()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(inPlace()).isEqualTo(1);
    }

    @Test
    void aLauncherWithWhichTheBoxDoesNotAnswerIsRejectedAndTheBoxRestarted() throws IOException {
        deposit(1);
        bootstrap().choose();
        commands.clear();
        answers = false;
        codes.put("1:surveiller", 1);
        assertThat(bootstrap().watch()).isEqualTo(1);
        assertThat(commands()).containsExactly("1:surveiller", "redémarrer", "0:surveiller");
        assertThat(inPlace()).isZero();
    }

    @Test
    void aLauncherThatClaimsTheBoxAnswersIsNotBelieved() throws IOException {
        deposit(1);
        bootstrap().choose();
        answers = false;
        assertThat(bootstrap().watch()).isEqualTo(1);
        assertThat(inPlace()).isZero();
    }

    @Test
    void aFrozenWatchIsRejectedWithoutRestartingAHealthyBox() throws IOException {
        deposit(1);
        bootstrap().choose();
        commands.clear();
        codes.put("1:surveiller", Bootstrap.TIMEOUT);
        assertThat(bootstrap().watch()).isEqualTo(1);
        assertThat(commands()).containsExactly("1:surveiller", "0:surveiller");
    }

    @Test
    void aLauncherThatCannotReadTheServerIsRejected() throws IOException {
        firstLauncherConfirmed();
        deposit(2);
        codes.put("2:interroger --complet", 1);
        bootstrap().choose();
        assertThat(bootstrap().watch()).isEqualTo(1);
        assertThat(inPlace()).isEqualTo(1);
        assertThat(messages).anyMatch(m -> m.contains("ne sait pas lire le serveur"));
    }

    @Test
    void anUnreachableServerPostponesTheVerdict() throws IOException {
        firstLauncherConfirmed();
        deposit(2);
        codes.put("2:interroger --complet", 1);
        codes.put("1:interroger --complet", 1);
        bootstrap().choose();
        assertThat(bootstrap().watch()).isZero();
        assertThat(inPlace()).as("pas encore confirmé").isEqualTo(1);
        assertThat(launchers().search(null, "box")).as("pas de nouveau redémarrage").isEmpty();

        for (int i = 0; i < 5; i++) {
            assertThat(bootstrap().choose()).as("les redémarrages ne comptent plus").isZero();
        }
        codes.put("2:surveiller", 1);
        assertThat(bootstrap().watch()).as("box en panne, plus tard : le lanceur n'est pas en cause").isEqualTo(1);
        assertThat(launchers().select().candidate()).isPresent();

        codes.clear();
        assertThat(bootstrap().update()).isZero();
        assertThat(inPlace()).as("la nuit suivante").isEqualTo(2);
    }

    @Test
    void theNightlyUpdateReportsOnlyWhatItRejectedItself() throws IOException {
        firstLauncherConfirmed();
        deposit(2);
        codes.put("2:interroger --complet", 1);
        codes.put("1:interroger --complet", 1);
        bootstrap().choose();
        bootstrap().watch();
        codes.remove("1:interroger --complet"); // le serveur répond de nouveau, mais pas au nouveau lanceur
        assertThat(bootstrap().update()).isEqualTo(1);
        assertThat(inPlace()).isEqualTo(1);

        // Écarté pendant le redémarrage que la mise à jour a demandé : la surveillance donnera l'alerte.
        deposit(3);
        codes.put("3:choisir --essai", 1);
        during = () -> {
            try {
                bootstrap().choose();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        assertThat(bootstrap().update()).isZero();
        assertThat(bootstrap().watch()).isEqualTo(1);
    }

    @Test
    void withoutServerTwoProofsAreEnough() throws IOException {
        hasServer = false;
        firstLauncherConfirmed();
        assertThat(bootstrap().update()).isZero();
        assertThat(commands()).containsExactly("1:mettre-a-jour");
    }

    @Test
    void aTrialInterruptedThreeTimesIsAFailure() throws IOException {
        deposit(1);
        for (int i = 0; i < 3; i++) {
            bootstrap().choose(); // puis coupure de courant, avant la surveillance
        }
        assertThat(launchers().select().candidate()).isPresent();
        commands.clear();
        assertThat(bootstrap().choose()).isZero();
        assertThat(commands()).containsExactly("0:choisir --essai");
        assertThat(launchers().select().candidate()).isEmpty();
    }

    @Test
    void aLauncherThatGetsTheChoiceKilledIsRejectedAndTheBoxStarted() throws IOException {
        deposit(1);
        bootstrap().choose();
        launchers().save(new LauncherStore.Trial(1, 1, false, false)); // l'amorce a été tuée avec lui
        commands.clear();
        answers = false;
        stopped = true;
        assertThat(bootstrap().watch()).as("alerte").isEqualTo(1);
        assertThat(commands()).containsExactly("redémarrer", "0:surveiller");
        assertThat(launchers().select().candidate()).isEmpty();
    }

    @Test
    void aBoxStoppedOnPurposeGivesNoVerdict() throws IOException {
        deposit(1);
        answers = false;
        stopped = true;
        for (int i = 0; i < 5; i++) {
            bootstrap().choose();
            assertThat(bootstrap().watch()).isZero();
        }
        assertThat(launchers().select().candidate()).isPresent();
    }

    @Test
    void aLauncherIsNeverTriedWithANewVersionOfTheBox() throws IOException {
        deposit(1);
        choices.put(0L, "/versions/8/box.jar\t0.8.0\t8\t7\t0\t-\n");
        assertThat(bootstrap().choose()).isZero();
        assertThat(bootstrap().watch()).isZero();
        assertThat(commands()).containsExactly("0:choisir --essai", "0:surveiller");
        choices.clear();
        bootstrap().choose();
        assertThat(commands()).contains("1:choisir --essai");
    }

    @Test
    void aRefusalIsRespectedButABrokenLauncherIsReplacedByTheOriginal() throws IOException {
        firstLauncherConfirmed();
        codes.put("1:choisir --essai", 1);
        assertThat(bootstrap().choose()).as("aucune version signée valide, par exemple").isEqualTo(1);
        assertThat(commands()).containsExactly("1:choisir --essai");
        codes.put("1:choisir --essai", 134);
        assertThat(bootstrap().choose()).isZero();
        assertThat(commands()).containsExactly("1:choisir --essai", "0:choisir --essai");
    }

    @Test
    void anAlteredOrForeignLauncherIsNeverRun() throws IOException {
        firstLauncherConfirmed();
        launcher(dir.resolve("maj/lanceur/depot"), 2, ReleaseManifest.BOX);
        bootstrap().choose();
        assertThat(launchers().select().candidate()).as("manifeste de la box").isEmpty();

        Files.writeString(dir.resolve("maj/lanceur/versions/1/lanceur.jar"), "lanceur x");
        commands.clear();
        assertThat(bootstrap().choose()).isZero();
        assertThat(commands()).containsExactly("0:choisir --essai");
        deposit(1);
        bootstrap().choose();
        assertThat(inPlace()).as("repris sans nouvel essai").isEqualTo(1);
    }

    @Test
    void anOlderLauncherIsNotTakenBack() throws IOException {
        deposit(3);
        bootstrap().choose();
        bootstrap().watch();
        deposit(2);
        bootstrap().choose();
        assertThat(launchers().select().candidate()).isEmpty();
        assertThat(inPlace()).isEqualTo(3);
        // Lanceur d'origine plus récent, posé par installer.sh : il sert aussitôt.
        launcher(dir.resolve("opt"), 5, ReleaseManifest.LAUNCHER);
        assertThat(launchers().select().stable().original()).isTrue();
        deposit(4);
        bootstrap().choose();
        assertThat(launchers().select().candidate()).isEmpty();
    }

    @Test
    void aServerNotReadForTwoWeeksIsReported() throws IOException {
        assertThat(bootstrap().update()).isZero();
        codes.put("0:interroger", 1);
        now = now.plus(Duration.ofDays(13));
        assertThat(bootstrap().update()).isZero();
        now = now.plus(Duration.ofDays(2));
        assertThat(bootstrap().update()).isEqualTo(1);
        codes.clear();
        assertThat(bootstrap().update()).isZero();
        Files.writeString(dir.resolve("maj/lanceur/recherche"), "pas une date");
        assertThat(bootstrap().update()).isZero();
    }

    @Test
    void anUnreadableTrialStartsAgain() throws IOException {
        deposit(1);
        bootstrap().choose();
        Files.writeString(dir.resolve("maj/lanceur/essai.json"), "{");
        bootstrap().choose();
        assertThat(bootstrap().watch()).isZero();
        assertThat(inPlace()).isEqualTo(1);
    }

    @Test
    void theBoxIsToldWhichLauncherIsInPlace() throws IOException {
        Path file = dir.resolve("maj/lanceur/en-place.json");
        bootstrap().choose();
        assertThat(file).hasContent("{\"version\":\"?\",\"sequence\":0,\"rejectedSequence\":0,\"base\":" + Bootstrap.BASE
                + ",\"serverReadAt\":\"" + now + "\"}");
        firstLauncherConfirmed();
        deposit(2);
        codes.put("2:choisir --essai", 1);
        bootstrap().choose();
        now = now.plus(Duration.ofDays(1));
        bootstrap().update();
        assertThat(file).hasContent("{\"version\":\"1.1\",\"sequence\":1,\"rejectedVersion\":\"1.2\","
                + "\"rejectedSequence\":2,\"base\":" + Bootstrap.BASE + ",\"serverReadAt\":\"" + now + "\"}");

        hasServer = false;
        bootstrap().watch();
        assertThat(file).content().doesNotContain("serverReadAt");
    }
}
