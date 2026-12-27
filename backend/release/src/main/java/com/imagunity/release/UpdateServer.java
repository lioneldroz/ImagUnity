package com.imagunity.release;

import com.imagunity.crypto.SignedDocument;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * Serveur de mises à jour : {@code <base>/latest.json} (manifeste signé de la dernière version),
 * {@code <base>/deploiement.json} (facultatif : {@link Rollout}) et {@code <base>/<artefact>}. Les mêmes fichiers, dans
 * {@code <base>/lanceur/}, décrivent le lanceur. Il n'est pas de confiance : ce qu'il envoie est limité en taille et en
 * temps, et vérifié ensuite par {@link ReleaseStore}.
 */
final class UpdateServer {

    static final String LATEST = "latest.json";
    static final String ROLLOUT = "deploiement.json";
    /** Plus long manifeste lu. */
    static final int MAX_MANIFEST = 1024 * 1024;

    private final String base;
    private final HttpClient http;
    private final TimedInputStream.Limits limits;

    UpdateServer(URI base, HttpClient http) {
        this(base, http, new TimedInputStream.Limits(Duration.ofMinutes(1), Duration.ofHours(1)));
    }

    UpdateServer(URI base, HttpClient http, TimedInputStream.Limits limits) {
        this.base = base.toString().replaceAll("/+$", "") + "/";
        this.http = http;
        this.limits = limits;
    }

    /** Partie du serveur qui publie le lanceur. */
    UpdateServer launcher() {
        return new UpdateServer(URI.create(base + "lanceur"), http, limits);
    }

    /**
     * Manifeste de la dernière version publiée, non vérifié.
     *
     * @throws NotFoundException si le serveur n'en publie aucune
     */
    SignedDocument latest() throws IOException, InterruptedException {
        try (InputStream body = get(LATEST)) {
            return SignedDocument.fromJson(text(body, LATEST));
        }
    }

    /** Déploiement de la version publiée ; vide si le serveur n'en a pas : toutes les box sont concernées. */
    Optional<Rollout> rollout() throws IOException, InterruptedException {
        try (InputStream body = get(ROLLOUT)) {
            return Optional.of(Rollout.parse(text(body, ROLLOUT)));
        } catch (NotFoundException e) {
            return Optional.empty();
        }
    }

    private static String text(InputStream body, String name) throws IOException {
        byte[] content = body.readNBytes(MAX_MANIFEST + 1);
        if (content.length > MAX_MANIFEST) {
            throw new IOException(name + " trop long");
        }
        return new String(content, StandardCharsets.UTF_8);
    }

    /**
     * Télécharge un artefact, sans dépasser la taille signée : un serveur compromis ne remplit pas le disque.
     *
     * @throws IOException si l'artefact n'a pas la taille signée
     */
    void download(ReleaseManifest.Artifact artifact, Path target) throws IOException, InterruptedException {
        try (InputStream body = get(artifact.name()); OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            long copied = 0;
            for (int read = body.read(buffer); read >= 0; read = body.read(buffer)) {
                copied += read;
                if (copied > artifact.size()) {
                    throw new IOException("Artefact plus long que la taille signée (" + artifact.size()
                            + " octets) : téléchargement abandonné");
                }
                out.write(buffer, 0, read);
            }
            if (copied != artifact.size()) {
                throw new IOException("Artefact tronqué : " + copied + " octets sur " + artifact.size());
            }
        }
    }

    private InputStream get(String name) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + name)).timeout(Duration.ofMinutes(10)).GET()
                .build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            if (response.statusCode() == 404) {
                throw new NotFoundException(name);
            }
            throw new IOException("HTTP " + response.statusCode() + " pour " + name);
        }
        return new TimedInputStream(response.body(), limits);
    }

    /** Fichier absent du serveur. */
    static final class NotFoundException extends IOException {

        private static final long serialVersionUID = 1L;

        NotFoundException(String name) {
            super("HTTP 404 pour " + name);
        }
    }
}
