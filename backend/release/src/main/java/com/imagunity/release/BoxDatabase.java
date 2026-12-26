package com.imagunity.release;

import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Base de la box autour de l'essai d'une nouvelle version. Celle-ci peut en changer le schéma, que la précédente ne
 * saurait plus lire : la base est copiée avant l'essai, et remise en place si la version est écartée.
 *
 * <pre>
 * &lt;données&gt;/imagunity.mv.db                    base en service
 * &lt;données&gt;/base-avant-essai/imagunity.mv.db   copie faite avant l'essai
 * &lt;données&gt;/base-avant-essai/numero            version à l'essai
 * &lt;données&gt;/base-ecartee/imagunity.mv.db       base laissée par la dernière version écartée, gardée pour examen
 * </pre>
 *
 * <p>À lancer avant chaque démarrage de la box, sous le compte de la box, la base fermée. Chaque étape peut être
 * interrompue (coupure de courant) puis reprise.
 */
final class BoxDatabase {

    static final String DATABASE = "imagunity.mv.db";
    static final String BACKUP = "base-avant-essai";
    static final String SET_ASIDE = "base-ecartee";
    private static final String NUMBER = "numero";
    private static final String TEMPORARY = ".nouveau";

    private final Path data;
    private final DurableFiles.Flusher flusher;
    private final Consumer<String> log;

    BoxDatabase(Path data, DurableFiles.Flusher flusher, Consumer<String> log) {
        this.data = data;
        this.flusher = flusher;
        this.log = log;
    }

    /**
     * Prépare la base pour la version qui va démarrer.
     *
     * @param sequence  numéro de cette version
     * @param confirmed numéro de la dernière version confirmée : inférieur à {@code sequence} pendant un essai
     */
    void prepare(long sequence, long confirmed) throws IOException {
        InstalledVersions.delete(data.resolve(BACKUP + TEMPORARY)); // copie interrompue
        Files.deleteIfExists(data.resolve(DATABASE + TEMPORARY));
        Optional<Long> saved = savedFor();
        boolean trial = sequence > confirmed;
        if (saved.isPresent()) {
            if (saved.get() <= confirmed) {
                // Essai réussi : la copie est dépassée. La remettre en place perdrait tout ce qui a suivi.
                InstalledVersions.delete(data.resolve(BACKUP));
            } else if (trial && saved.get() == sequence) {
                return; // redémarrage pendant l'essai : la base a pu changer, la copie reste celle d'avant
            } else {
                restore(saved.get());
            }
        }
        if (trial) {
            save(sequence);
        }
    }

    /** Version pour laquelle la copie a été faite, s'il y en a une. */
    private Optional<Long> savedFor() throws IOException {
        try {
            return Optional.of(Long.parseLong(Files.readString(data.resolve(BACKUP).resolve(NUMBER),
                    StandardCharsets.UTF_8).strip()));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (NumberFormatException e) {
            throw new ReleaseException("Copie de la base illisible (" + data.resolve(BACKUP).resolve(NUMBER)
                    + ") : elle ne dit plus de quel essai elle vient");
        }
    }

    private void save(long sequence) throws IOException {
        InstalledVersions.delete(data.resolve(SET_ASIDE)); // essai précédent
        Path database = data.resolve(DATABASE);
        Path staging = Files.createDirectories(data.resolve(BACKUP + TEMPORARY));
        if (Files.exists(database)) {
            Files.copy(database, staging.resolve(DATABASE));
            flusher.force(staging.resolve(DATABASE));
        }
        Files.writeString(staging.resolve(NUMBER), Long.toString(sequence), StandardCharsets.UTF_8);
        flusher.force(staging.resolve(NUMBER));
        flusher.force(staging);
        Files.move(staging, data.resolve(BACKUP), StandardCopyOption.ATOMIC_MOVE);
        flusher.force(data);
        log.accept("Base copiée avant l'essai de la version n° " + sequence);
    }

    private void restore(long rejected) throws IOException {
        Path database = data.resolve(DATABASE);
        Path copy = data.resolve(BACKUP).resolve(DATABASE);
        Path restored = data.resolve(DATABASE + TEMPORARY);
        if (Files.exists(copy)) {
            Files.copy(copy, restored);
            flusher.force(restored);
        }
        // Déjà mise de côté : reprise après une interruption, la base en place est peut-être déjà la bonne.
        Path aside = data.resolve(SET_ASIDE).resolve(DATABASE);
        if (Files.exists(database) && !Files.exists(aside)) {
            Files.createDirectories(aside.getParent());
            Files.move(database, aside, StandardCopyOption.ATOMIC_MOVE);
            flusher.force(aside.getParent());
        }
        if (Files.exists(restored)) {
            Files.move(restored, database, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        flusher.force(data);
        InstalledVersions.delete(data.resolve(BACKUP));
        log.accept("Base d'avant l'essai de la version n° " + rejected + " remise en place ; celle de l'essai est gardée "
                + "dans " + SET_ASIDE);
    }
}
