package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Essai d'une nouvelle version : confirmée si la box répond, écartée sinon. */
class TrialTest {

    private static final HybridKeyPair PUBLISHER = HybridKeyPair.generate();
    private static final Instant NOW = Instant.parse("2026-12-26T03:00:00Z");

    @TempDir
    Path dir;

    private final List<String> messages = new ArrayList<>();

    private ReleaseStore store() {
        return new ReleaseStore(dir.resolve("maj"), new ReleaseVerifier(PUBLISHER.publicKey(), ReleaseManifest.BOX),
                Clock.fixed(NOW, ZoneOffset.UTC), messages::add);
    }

    private static SignedDocument manifest(Path jar, long sequence) throws IOException {
        return new ReleaseManifest(Suite.ID, ReleaseManifest.BOX, "0." + sequence + ".0", sequence,
                new ReleaseManifest.Artifact(jar.getFileName().toString(), Files.size(jar),
                        ReleaseVerifier.sha256(jar)), NOW).sign(PUBLISHER);
    }

    private Path bundled(long sequence) throws IOException {
        Path jar = Files.writeString(Files.createDirectories(dir.resolve("opt")).resolve("box.jar"),
                "logiciel " + sequence);
        Files.writeString(Path.of(jar + ReleaseStore.MANIFEST_SUFFIX), manifest(jar, sequence).toJson());
        return jar;
    }

    private void deposit(long sequence) throws IOException {
        Path jar = Files.writeString(Files.createDirectories(dir.resolve("maj/depot")).resolve("box.jar"),
                "logiciel " + sequence);
        Files.writeString(Path.of(jar + ReleaseStore.MANIFEST_SUFFIX), manifest(jar, sequence).toJson());
        store().importDepot();
    }

    private long sequence(ReleaseStore.Choice choice) {
        return choice.manifest().sequence();
    }

    private long executed() {
        return store().installed().orElseThrow().sequence();
    }

    @Test
    void aNewVersionIsRetainedOnlyOnceConfirmed() throws IOException {
        Path image = bundled(1);
        ReleaseStore.Choice first = store().choose(image, true);
        assertThat(first.confirmed()).as("première installation : rien vers quoi revenir").isEqualTo(1);
        deposit(2);
        store().choose(image, true);
        store().confirm(image, 2);
        deposit(3);

        ReleaseStore.Choice trial = store().choose(image, true);
        assertThat(sequence(trial)).isEqualTo(3);
        assertThat(trial.confirmed()).isEqualTo(2);
        assertThat(executed()).as("pas encore retenue").isEqualTo(2);
        assertThat(dir.resolve("maj/versions/2")).as("version précédente gardée").exists();
        assertThat(store().choose(image, true)).as("redémarrage pendant l'essai").isEqualTo(trial);

        store().confirm(image, 3);
        assertThat(executed()).isEqualTo(3);
        assertThat(dir.resolve("maj/versions/2")).doesNotExist();
        assertThat(store().choose(image, true).confirmed()).isEqualTo(3);
        store().confirm(image, 3);
        assertThatThrownBy(() -> store().reject(image, 3)).isInstanceOf(ReleaseException.class)
                .hasMessageContaining("retour en arrière refusé");
    }

    @Test
    void aRejectedVersionGivesWayToThePreviousOneAndIsNotTriedAgain() throws IOException {
        Path image = bundled(1);
        store().choose(image, true);
        deposit(2);
        store().choose(image, true);

        store().reject(image, 2);
        assertThat(store().highestInstalled()).as("n'annonce pas de mise à jour prête").isZero();
        ReleaseStore.Choice back = store().choose(image, true);
        assertThat(sequence(back)).isEqualTo(1);
        assertThat(back.confirmed()).isEqualTo(1);
        assertThat(dir.resolve("maj/versions/2")).doesNotExist();
        assertThat(store().lastRejected()).contains(new ReleaseStore.Rejected(2, "0.2.0", NOW));
        assertThatThrownBy(() -> store().confirm(image, 2)).hasMessageContaining("absente de cette box, ou écartée");

        // La version corrigée est essayée, et sa confirmation fait oublier la version écartée.
        deposit(3);
        assertThat(sequence(store().choose(image, true))).isEqualTo(3);
        store().confirm(image, 3);
        assertThat(store().lastRejected()).isEmpty();
    }

    @Test
    void aRejectedVersionDeliveredByAnArchiveIsSkippedToo() throws IOException {
        store().choose(bundled(1), true);
        deposit(2);
        store().choose(bundled(1), true);
        store().confirm(bundled(1), 2);

        Path newer = bundled(3);
        assertThat(sequence(store().choose(newer, true))).isEqualTo(3);
        store().reject(newer, 3);
        assertThat(sequence(store().choose(newer, true))).isEqualTo(2);
    }

    @Test
    void depositingARejectedVersionAsksForANewTrial() throws IOException {
        Path image = bundled(1);
        store().choose(image, true);
        deposit(2);
        store().choose(image, true);
        store().reject(image, 2);
        store().choose(image, true);

        deposit(2);

        assertThat(messages).anyMatch(m -> m.contains("nouvel essai demandé"));
        assertThat(store().highestInstalled()).isEqualTo(2);
        assertThat(sequence(store().choose(image, true))).isEqualTo(2);
    }

    @Test
    void withoutAPreviousVersionTheNewOneIsRetainedAtOnce() throws IOException {
        Path image = bundled(1);
        store().choose(image, true);
        // Archive d'installation plus récente : elle remplace la seule version de la box.
        ReleaseStore.Choice choice = store().choose(bundled(2), true);
        assertThat(choice.confirmed()).isEqualTo(2);
        assertThat(executed()).isEqualTo(2);
    }

    @Test
    void anUnreadableListOfRejectedVersionsIsIgnored() throws IOException {
        Path image = bundled(1);
        store().choose(image, true);
        Files.writeString(dir.resolve("maj/ecartees.json"), "{");
        assertThat(sequence(store().choose(image, true))).isEqualTo(1);
        assertThat(messages).anyMatch(m -> m.contains("ecartees.json"));
    }

    @Test
    void stateWrittenByANewerLauncherIsStillRead() throws IOException {
        store().choose(bundled(1), true);
        for (String state : List.of(ExecutedVersion.STATE, ExecutedVersion.COPY)) {
            Files.writeString(dir.resolve("maj").resolve(state),
                    "{\"sequence\":1,\"version\":\"0.1.0\",\"at\":\"2026-12-26T03:00:00Z\",\"futur\":{\"a\":1}}");
        }
        Files.writeString(dir.resolve("maj").resolve(RejectedVersions.FILE), "{\"futur\":1,\"versions\":["
                + "{\"sequence\":2,\"version\":\"0.2.0\",\"at\":\"2026-12-26T03:00:00Z\",\"futur\":1}]}");
        assertThat(sequence(store().choose(bundled(1), true))).isEqualTo(1);
        assertThat(store().lastRejected()).contains(new ReleaseStore.Rejected(2, "0.2.0", NOW));
    }
}
