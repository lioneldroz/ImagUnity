package com.imagunity.directory.admin;

import com.imagunity.directory.Digests;
import com.imagunity.directory.Json;
import com.imagunity.directory.admin.LocalInterface.Refusal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import tools.jackson.databind.JsonNode;

/** Sauvegarde du dossier de l'organisation : archive remise au navigateur, et rappel des fichiers modifiés. */
final class BackupTab {

    private final InterfaceSession session;
    private final Path keys;
    private final Path codesFile;
    private final Clock clock;
    private final PrintStream out;

    BackupTab(InterfaceSession session, Path keys, Path codesFile, Clock clock, PrintStream out) {
        this.session = session;
        this.keys = keys;
        this.codesFile = codesFile;
        this.clock = clock;
        this.out = out;
    }

    /** Trace de la dernière sauvegarde : date et empreinte de chaque fichier copié. */
    private Path record() {
        return keys.toAbsolutePath().resolveSibling("sauvegarde.json");
    }

    /**
     * Fichiers à sauvegarder : la clé (chiffrée), sa clé publique, les codes d'enrôlement. Pas la clé de fraîcheur, en
     * clair et remplacée chaque mois.
     */
    private List<Path> files() {
        return Stream.of(keys, LocalInterface.publicFile(keys), codesFile).map(Path::toAbsolutePath)
                .filter(Files::isRegularFile).toList();
    }

    /** Date de la dernière sauvegarde, et fichiers modifiés ou créés depuis. */
    Map<String, Object> state() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        Map<String, String> recorded = Map.of();
        Path record = record();
        if (Files.isRegularFile(record)) {
            try {
                JsonNode r = Json.MAPPER.readTree(Files.readString(record));
                state.put("le", r.path("le").asString(null));
                Map<String, String> files = new LinkedHashMap<>();
                r.path("fichiers").properties().forEach(e -> files.put(e.getKey(), e.getValue().asString("")));
                recorded = files;
            } catch (RuntimeException e) {
                // trace illisible : comme si aucune sauvegarde n'avait été faite
            }
        }
        List<String> changed = new ArrayList<>();
        for (Path file : files()) {
            String name = file.getFileName().toString();
            if (!Digests.hex(Files.readAllBytes(file)).equals(recorded.get(name))) {
                changed.add(name);
            }
        }
        state.put("modifies", changed);
        state.put("fichiers", files().stream().map(f -> f.getFileName().toString()).toList());
        return state;
    }

    /**
     * Archive zip des fichiers de l'organisation, à enregistrer sur un support séparé ; la date et l'empreinte des
     * fichiers sont retenues pour le rappel.
     */
    Map<String, Object> backup() throws IOException {
        if (!session.initialized()) {
            throw new Refusal(409, "Aucune organisation sur ce poste : rien à sauvegarder");
        }
        Instant now = clock.instant();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Map<String, String> hashes = new LinkedHashMap<>();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Path file : files()) {
                String name = file.getFileName().toString();
                if (hashes.containsKey(name)) {
                    continue;
                }
                ZipEntry entry = new ZipEntry(name);
                entry.setLastModifiedTime(Files.getLastModifiedTime(file));
                zip.putNextEntry(entry);
                zip.write(Files.readAllBytes(file));
                zip.closeEntry();
                hashes.put(name, Digests.hex(Files.readAllBytes(file)));
            }
            zip.putNextEntry(new ZipEntry("LISEZMOI.txt"));
            zip.write(("Sauvegarde du dossier de l'organisation « " + session.publicKey().organization() + " » ("
                    + session.publicKey().key().shortCode() + "), le " + now + ".\n\n"
                    + "organisation.json est la clé privée, chiffrée par la phrase de passe : rangez cette archive sur "
                    + "un support séparé (clé USB au coffre), et la phrase de passe ailleurs.\n"
                    + "Pour restaurer : recopier ces fichiers dans le dossier de l'outil du responsable.\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("le", now.toString());
        record.put("fichiers", hashes);
        Files.writeString(record(), Json.MAPPER.writeValueAsString(record));
        String day = now.atZone(ZoneOffset.UTC).toLocalDate().toString();
        out.println("Sauvegarde du dossier de l'organisation remise au navigateur (" + String.join(", ",
                hashes.keySet()) + ")");
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("nom", "imagunity-sauvegarde-" + session.publicKey().organization() + "-" + day + ".zip");
        answer.put("contenu", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        answer.put("sauvegarde", state());
        return answer;
    }
}
