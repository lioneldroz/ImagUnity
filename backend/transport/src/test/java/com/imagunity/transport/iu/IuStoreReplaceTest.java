package com.imagunity.transport.iu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Remplacement d'un fichier d'état que Windows refuse un instant (antivirus, indexation). */
class IuStoreReplaceTest {

    @TempDir
    Path dir;

    private final AtomicInteger attempts = new AtomicInteger();
    private Path tmp;
    private Path file;

    @BeforeEach
    void setUp() throws IOException {
        file = Files.writeString(dir.resolve("contacts.json"), "ancien");
        tmp = Files.writeString(dir.resolve("contacts.json.tmp"), "nouveau");
    }

    /** Refuse les {@code refusals} premiers essais, puis remplace le fichier. */
    private IuStore.Mover deniedFor(int refusals) {
        return (from, to) -> {
            if (attempts.incrementAndGet() <= refusals) {
                throw new AccessDeniedException(to.toString());
            }
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        };
    }

    @Test
    void aBriefRefusalIsRetried() throws IOException {
        IuStore.replace(tmp, file, deniedFor(3));

        assertThat(file).hasContent("nouveau");
        assertThat(tmp).doesNotExist();
        assertThat(attempts).hasValue(4);
    }

    @Test
    void aLastingRefusalIsReportedAndKeepsTheFormerFile() {
        assertThatThrownBy(() -> IuStore.replace(tmp, file, deniedFor(Integer.MAX_VALUE)))
                .isInstanceOf(AccessDeniedException.class);

        assertThat(attempts).hasValue(IuStore.REPLACE_ATTEMPTS);
        assertThat(file).hasContent("ancien");
    }

    @Test
    void otherFailuresAreNotRetried() {
        assertThatThrownBy(() -> IuStore.replace(tmp, file, (from, to) -> {
            attempts.incrementAndGet();
            throw new NoSuchFileException(from.toString());
        })).isInstanceOf(NoSuchFileException.class);

        assertThat(attempts).hasValue(1);
    }

    @Test
    void anInterruptedThreadDoesNotInsist() {
        Thread.currentThread().interrupt(); // arrêt de la box

        assertThatThrownBy(() -> IuStore.replace(tmp, file, deniedFor(1))).isInstanceOf(AccessDeniedException.class);

        assertThat(Thread.interrupted()).as("interruption transmise").isTrue();
        assertThat(attempts).hasValue(1);
    }
}
