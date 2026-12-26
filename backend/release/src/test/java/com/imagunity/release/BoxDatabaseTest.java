package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Base de la box : copiée avant l'essai d'une version, remise en place si elle est écartée. */
class BoxDatabaseTest {

    @TempDir
    Path data;

    private final List<String> messages = new ArrayList<>();
    private Path database;
    private Path copy;
    private Path aside;

    @BeforeEach
    void setUp() {
        database = data.resolve("imagunity.mv.db");
        copy = data.resolve("base-avant-essai/imagunity.mv.db");
        aside = data.resolve("base-ecartee/imagunity.mv.db");
    }

    private void prepare(long sequence, long confirmed) throws IOException {
        new BoxDatabase(data, path -> { }, messages::add).prepare(sequence, confirmed);
    }

    @Test
    void aFailedTrialRestoresTheDatabase() throws IOException {
        Files.writeString(database, "schéma 1");
        prepare(2, 1);
        assertThat(copy).hasContent("schéma 1");

        Files.writeString(database, "schéma 2, à moitié");
        prepare(2, 1);
        assertThat(copy).as("redémarrage pendant l'essai : la copie n'est pas écrasée").hasContent("schéma 1");

        prepare(1, 1);
        assertThat(database).hasContent("schéma 1");
        assertThat(aside).as("rien n'est perdu").hasContent("schéma 2, à moitié");
        assertThat(copy.getParent()).doesNotExist();

        Files.writeString(database, "schéma 1, suite");
        prepare(1, 1);
        assertThat(database).as("remise en place une seule fois").hasContent("schéma 1, suite");
    }

    @Test
    void afterAConfirmationTheOldCopyIsNeverRestored() throws IOException {
        Files.writeString(database, "schéma 1");
        prepare(2, 1);
        // Confirmée, la box tourne des semaines sans redémarrer ; la copie de l'essai est encore là.
        Files.writeString(database, "schéma 2, des semaines de transferts");

        prepare(3, 2);
        assertThat(database).hasContent("schéma 2, des semaines de transferts");
        assertThat(copy).hasContent("schéma 2, des semaines de transferts");

        prepare(3, 3);
        assertThat(copy.getParent()).doesNotExist();
        assertThat(database).hasContent("schéma 2, des semaines de transferts");
    }

    @Test
    void anotherVersionOnTrialStartsFromTheConfirmedDatabase() throws IOException {
        Files.writeString(database, "schéma 1");
        prepare(2, 1);
        Files.writeString(database, "schéma 2");

        prepare(3, 1);

        assertThat(database).hasContent("schéma 1");
        assertThat(copy).hasContent("schéma 1");
        assertThat(data.resolve("base-avant-essai/numero")).hasContent("3");
    }

    @Test
    void anInterruptedRestorationIsResumed() throws IOException {
        Files.writeString(database, "schéma 1");
        prepare(2, 1);
        // Coupure après la mise de côté, avant la remise en place.
        Files.createDirectories(aside.getParent());
        Files.move(database, aside);
        Files.writeString(aside, "schéma 2");
        Files.writeString(data.resolve("imagunity.mv.db.nouveau"), "sché");

        prepare(1, 1);

        assertThat(database).hasContent("schéma 1");
        assertThat(aside).hasContent("schéma 2");
    }

    @Test
    void anInterruptedCopyIsStartedAgain() throws IOException {
        Files.writeString(database, "schéma 1");
        Files.writeString(Files.createDirectories(data.resolve("base-avant-essai.nouveau")).resolve("imagunity.mv.db"),
                "sché");
        prepare(2, 1);
        assertThat(copy).hasContent("schéma 1");
        assertThat(data.resolve("base-avant-essai.nouveau")).doesNotExist();
    }

    @Test
    void aBoxWithoutDatabaseGetsNoneBack() throws IOException {
        prepare(2, 1);
        Files.writeString(database, "créée par l'essai");
        prepare(1, 1);
        assertThat(database).doesNotExist();
        assertThat(aside).hasContent("créée par l'essai");
    }

    @Test
    void anUnreadableCopyIsNotGuessed() throws IOException {
        Files.writeString(database, "schéma 1");
        Files.writeString(Files.createDirectories(copy.getParent()).resolve("numero"), "?");
        assertThatThrownBy(() -> prepare(1, 1)).isInstanceOf(ReleaseException.class).hasMessageContaining("numero");
        assertThat(database).hasContent("schéma 1");
    }
}
