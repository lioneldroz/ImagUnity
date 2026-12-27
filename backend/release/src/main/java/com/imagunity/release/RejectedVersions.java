package com.imagunity.release;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.TrustException;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Versions écartées par cette box après un essai manqué, dans {@code ecartees.json} : elles ne sont ni choisies, ni
 * téléchargées de nouveau. Sans cela, la box retenterait chaque nuit la même mise à jour. Une version confirmée plus
 * récente les fait oublier.
 *
 * <p>Comme pour {@code etat.json}, un champ inconnu est ignoré : un lanceur doit relire ce qu'un lanceur plus récent
 * a écrit, pour pouvoir le remplacer s'il échoue.
 *
 * <p>Ce fichier ne protège de rien : illisible, il est ignoré, et la version est essayée une fois de plus.
 */
final class RejectedVersions {

    static final String FILE = "ecartees.json";

    private final Path dir;
    private final DurableFiles.Flusher flusher;
    private final Consumer<String> log;

    RejectedVersions(Path dir, DurableFiles.Flusher flusher, Consumer<String> log) {
        this.dir = dir;
        this.flusher = flusher;
        this.log = log;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Content(List<ReleaseStore.Rejected> versions) {

        Content {
            versions = versions == null ? List.of() : List.copyOf(versions);
        }
    }

    List<ReleaseStore.Rejected> all() {
        Path file = dir.resolve(FILE);
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            return Json.read(Files.readString(file, StandardCharsets.UTF_8), Content.class, "contenu").versions();
        } catch (IOException | TrustException e) {
            log.accept("Liste des versions écartées illisible (" + FILE + "), ignorée : " + e.getMessage());
            return List.of();
        }
    }

    boolean contains(long sequence) {
        return all().stream().anyMatch(r -> r.sequence() == sequence);
    }

    /** La plus récente. */
    Optional<ReleaseStore.Rejected> latest() {
        return all().stream().max(Comparator.comparingLong(ReleaseStore.Rejected::sequence));
    }

    void add(long sequence, String version, Instant at) throws IOException {
        List<ReleaseStore.Rejected> versions = new ArrayList<>(all());
        versions.removeIf(r -> r.sequence() == sequence);
        versions.add(new ReleaseStore.Rejected(sequence, version, at));
        save(versions);
    }

    /** Permet un nouvel essai de cette version ; @return vrai si elle était écartée */
    boolean remove(long sequence) throws IOException {
        List<ReleaseStore.Rejected> versions = new ArrayList<>(all());
        if (!versions.removeIf(r -> r.sequence() == sequence)) {
            return false;
        }
        save(versions);
        return true;
    }

    /** Oublie les versions plus anciennes que celle-ci, ou celle-ci même : l'anti-retour en arrière suffit. */
    void forgetUpTo(long sequence) throws IOException {
        List<ReleaseStore.Rejected> versions = new ArrayList<>(all());
        if (versions.removeIf(r -> r.sequence() <= sequence)) {
            save(versions);
        }
    }

    private void save(List<ReleaseStore.Rejected> versions) throws IOException {
        Files.createDirectories(dir);
        Path temporary = dir.resolve(FILE + ".nouveau");
        Files.writeString(temporary, Json.write(new Content(versions)), StandardCharsets.UTF_8);
        flusher.force(temporary);
        Files.move(temporary, dir.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        flusher.force(dir);
    }
}
