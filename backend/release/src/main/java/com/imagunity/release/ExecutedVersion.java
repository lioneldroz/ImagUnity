package com.imagunity.release;

import com.imagunity.crypto.Json;
import com.imagunity.crypto.TrustException;
import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Dernière version exécutée, qui interdit un retour en arrière, gardée en deux exemplaires : {@code etat.json} et
 * {@code etat.copie.json}. Si l'un est illisible (disque abîmé, modification à la main), l'autre suffit ; s'ils
 * diffèrent, le numéro le plus haut l'emporte. Aucun des deux lisible : refus, car repartir de zéro permettrait un
 * retour en arrière. Un champ inconnu est ignoré : il vient d'un lanceur plus récent.
 */
final class ExecutedVersion {

    static final String STATE = "etat.json";
    static final String COPY = "etat.copie.json";

    private final Path dir;
    private final DurableFiles.Flusher flusher;

    ExecutedVersion(Path dir, DurableFiles.Flusher flusher) {
        this.dir = dir;
        this.flusher = flusher;
    }

    /**
     * Ce que disent les deux exemplaires.
     *
     * @param installed  dernière version exécutée ; vide si la box n'a encore rien exécuté
     * @param intact     vrai si les deux exemplaires la donnent
     * @param unreadable noms des exemplaires illisibles
     */
    record Read(Optional<ReleaseStore.Installed> installed, boolean intact, List<String> unreadable) {
    }

    /** @throws ReleaseException si aucun exemplaire n'est lisible, et qu'au moins un existe */
    Read read() {
        List<ReleaseStore.Installed> found = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        String cause = null;
        for (String name : List.of(STATE, COPY)) {
            Path file = dir.resolve(name);
            if (!Files.exists(file)) {
                continue;
            }
            try {
                found.add(Json.read(Files.readString(file, StandardCharsets.UTF_8), ReleaseStore.Installed.class,
                        "contenu"));
            } catch (IOException | TrustException e) {
                unreadable.add(name);
                cause = e.getMessage();
            }
        }
        if (found.isEmpty() && !unreadable.isEmpty()) {
            throw new ReleaseException("État des mises à jour illisible (" + String.join(", ", unreadable) + " dans "
                    + dir + ") : " + cause + ". La box ne sait plus quelle version elle a exécutée, et refuse un "
                    + "retour en arrière. Vérifier dans le journal le numéro de la dernière version démarrée, "
                    + "supprimer " + STATE + " et " + COPY + ", redémarrer, puis vérifier que ce numéro n'a pas "
                    + "baissé");
        }
        boolean intact = found.size() == 2 && found.getFirst().equals(found.getLast());
        return new Read(found.stream().max(Comparator.comparingLong(ReleaseStore.Installed::sequence)), intact,
                unreadable);
    }

    void save(ReleaseStore.Installed installed) throws IOException {
        Files.createDirectories(dir);
        for (String name : List.of(STATE, COPY)) {
            Path temporary = dir.resolve(name + ".nouveau");
            Files.writeString(temporary, Json.write(installed), StandardCharsets.UTF_8);
            // Forcé avant d'être renommé, un exemplaire après l'autre : une coupure de courant en laisse un lisible.
            flusher.force(temporary);
            Files.move(temporary, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            flusher.force(dir);
        }
    }
}
