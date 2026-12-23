package com.imagunity.configuration;

import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/** Fichier où la box garde l'état de la configuration centrale d'un démarrage à l'autre. */
final class ConfigurationFile {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * État gardé.
     *
     * @param document  document appliqué, ou {@code null} (aucun)
     * @param appliedAt date d'application
     * @param floor     plus haute version déjà appliquée : une box sans configuration n'applique un document de numéro
     *                  inférieur ou égal que si elle l'a déjà vu ({@code seen})
     * @param seen      documents vérifiés déjà vus
     */
    record State(String document, Instant appliedAt, Long floor, List<String> seen) {

        /** Champs absents d'un fichier écrit par une version antérieure. */
        State {
            floor = floor == null ? 0L : floor;
            seen = seen == null ? List.of() : List.copyOf(seen);
        }
    }

    private final Path file;
    private final DurableFiles.Flusher flusher;

    ConfigurationFile(Path file, DurableFiles.Flusher flusher) {
        this.file = file.toAbsolutePath();
        this.flusher = flusher;
    }

    /**
     * État gardé, ou vide au premier démarrage.
     *
     * @throws IOException      si le fichier ne se lit pas
     * @throws RuntimeException si son contenu est abîmé
     */
    Optional<State> read() throws IOException {
        return Files.exists(file)
                ? Optional.of(JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class))
                : Optional.empty();
    }

    /**
     * Remplace l'état gardé. Contenu puis nom forcés sur le disque : après une coupure de courant, un fichier vide
     * ferait oublier la configuration appliquée et la plus haute version déjà appliquée.
     */
    void write(State state) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, JSON.writeValueAsString(state), StandardCharsets.UTF_8);
        flusher.force(temp);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        flusher.force(file.getParent());
    }
}
