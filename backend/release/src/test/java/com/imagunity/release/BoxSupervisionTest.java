package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Surveillance de la box et mise à jour de la nuit, sur une machine simulée dont le temps avance seul. */
class BoxSupervisionTest {

    private static final Duration LIMIT = Duration.ofSeconds(600);
    private static final Duration PAUSE = Duration.ofSeconds(5);

    @TempDir
    Path dir;

    private final ByteArrayOutputStream messages = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(messages, true, StandardCharsets.UTF_8);
    private final List<String> actions = new ArrayList<>();
    private final Machine machine = new Machine();

    /** Machine simulée : son état dépend du nombre de secondes écoulées. */
    private final class Machine implements BoxMachine {

        private int seconds;
        private IntPredicate healthy = s -> true;
        private IntPredicate stopped = s -> false;
        private IntUnaryOperator receptions = s -> 0;
        private Runnable onRestart = () -> { };

        @Override
        public boolean answers() {
            return healthy.test(seconds);
        }

        @Override
        public boolean stopped() {
            return stopped.test(seconds);
        }

        @Override
        public int receptions() {
            return receptions.applyAsInt(seconds);
        }

        @Override
        public void restart() {
            actions.add("redémarrer à " + seconds);
            onRestart.run();
        }

        @Override
        public Duration uptime() {
            return Duration.ofSeconds(seconds);
        }

        @Override
        public void pause(Duration duration) {
            seconds += (int) duration.toSeconds();
        }
    }

    private final class Verdict implements TrialWatch.Verdict {

        private int failures;

        @Override
        public void confirm(long sequence) throws IOException {
            if (failures-- > 0) {
                throw new IOException("disque plein");
            }
            actions.add("confirmer " + sequence);
        }

        @Override
        public void reject(long sequence) {
            actions.add("écarter " + sequence);
        }
    }

    private final Verdict verdict = new Verdict();

    @BeforeEach
    void started() {
        started("3\t2");
    }

    private void started(String numbers) {
        try {
            Files.writeString(dir.resolve("choix"), "/versions/box.jar\t0.3.0\t" + numbers + "\n");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private int watch() throws IOException {
        return new TrialWatch(machine, verdict, dir.resolve("choix"), dir.resolve("signalee"), LIMIT, PAUSE, out, out)
                .run();
    }

    private String messages() {
        return messages.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aVersionThatAnswersThirtySecondsInARowIsConfirmed() throws IOException {
        machine.healthy = s -> s != 20; // une réponse manquée : les vérifications repartent de zéro
        assertThat(watch()).isZero();
        assertThat(actions).containsExactly("confirmer 3");
        assertThat(machine.seconds).isEqualTo(50);
    }

    @Test
    void aSilentVersionGivesWayToThePreviousOne() throws IOException {
        machine.healthy = s -> false;
        machine.onRestart = () -> {
            started("2\t2\t3\t0.3.0");
            machine.healthy = s -> true;
        };
        assertThat(watch()).as("alerte").isEqualTo(1);
        assertThat(actions).containsExactly("écarter 3", "redémarrer à 600");
        assertThat(messages()).contains("Version n° 3 écartée : box revenue à la version n° 2, en bonne santé");
    }

    @Test
    void aPreviousVersionThatDoesNotAnswerEitherIsReported() throws IOException {
        machine.healthy = s -> false;
        machine.onRestart = () -> started("2\t2");
        assertThat(watch()).isEqualTo(1);
        assertThat(messages()).contains("ne répond pas non plus sur la version n° 2");
    }

    @Test
    void theDelayStartsAgainForAnotherVersion() throws IOException {
        machine.healthy = s -> {
            if (s == 500) {
                started("4\t2");
            }
            return s >= 900; // plus tard que le premier délai
        };
        assertThat(watch()).isZero();
        assertThat(actions).containsExactly("confirmer 4");
    }

    @Test
    void aBoxStoppedOnPurposeGetsNoVerdict() throws IOException {
        machine.healthy = s -> false;
        machine.stopped = s -> s != 5;
        assertThat(watch()).isZero();
        assertThat(actions).isEmpty();
        assertThat(machine.seconds).as("trois vérifications de suite").isEqualTo(20);
    }

    @Test
    void aVersionThatCannotBeRetainedStaysOnTrial() throws IOException {
        verdict.failures = 2;
        assertThat(watch()).isZero();
        assertThat(actions).containsExactly("confirmer 3");
        verdict.failures = 3;
        assertThat(watch()).isEqualTo(1);
        assertThat(messages()).contains("disque plein", "en bonne santé, mais non retenue");
    }

    @Test
    void outsideATrialASilentBoxIsReportedOnceUntilItAnswersAgain() throws IOException {
        started("2\t2");
        machine.healthy = s -> false;
        assertThat(watch()).isEqualTo(1);
        assertThat(watch()).as("déjà signalée").isZero();
        machine.healthy = s -> true;
        assertThat(watch()).isZero();
        machine.healthy = s -> false;
        assertThat(watch()).isEqualTo(1);
        assertThat(actions).isEmpty();
    }

    @Test
    void anUnknownChoiceIsNeverRejected() throws IOException {
        Files.delete(dir.resolve("choix"));
        machine.healthy = s -> false;
        assertThat(watch()).isEqualTo(1);
        started("non-verifiee");
        assertThat(watch()).isZero();
        assertThat(actions).isEmpty();
    }

    private int update(boolean newer, int quiet) throws IOException {
        return new NightlyUpdate(machine, () -> new NightlyUpdate.Found(newer, 3, false), Duration.ofSeconds(quiet), PAUSE,
                out, out).run();
    }

    @Test
    void theRestartWaitsForAMinuteWithoutReception() throws IOException {
        machine.receptions = s -> s < 100 || s == 120 ? 1 : 0;
        assertThat(update(true, 3600)).isZero();
        assertThat(actions).containsExactly("redémarrer à 180");
        assertThat(messages()).containsOnlyOnce("Réception DICOM en cours (1)");
    }

    @Test
    void theRestartDoesNotWaitForever() throws IOException {
        machine.receptions = s -> 2;
        assertThat(update(true, 3600)).isZero();
        assertThat(update(true, 0)).as("0 : ne pas attendre").isZero();
        assertThat(actions).containsExactly("redémarrer à 3600", "redémarrer à 3600");
        assertThat(messages()).containsOnlyOnce("Pas de moment calme en 3600 s");
    }

    @Test
    void anUpToDateBoxThatIsDownIsReported() throws IOException {
        machine.healthy = s -> s >= 50;
        assertThat(update(false, 0)).isZero();
        machine.healthy = s -> false;
        assertThat(update(false, 0)).isEqualTo(1);
        machine.stopped = s -> true;
        assertThat(update(false, 0)).as("arrêtée volontairement").isZero();
        assertThat(actions).isEmpty();
    }
}
