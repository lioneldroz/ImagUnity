package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Appels de l'outil du responsable au service d'annuaire ; le compte de dépôt n'est demandé qu'au besoin. */
final class DirectoryCalls {

    private static final Duration CONNECTION = Duration.ofSeconds(10);
    /** Temps laissé à l'annuaire pour répondre en entier. */
    private static final Duration ANSWER = Duration.ofSeconds(30);

    private final String directory;
    private final Supplier<String> account;
    private final Duration limit;

    DirectoryCalls(String directory, Supplier<String> account) {
        this(directory, account, ANSWER);
    }

    /** @param limit temps laissé à l'annuaire pour répondre en entier (essais) */
    DirectoryCalls(String directory, Supplier<String> account, Duration limit) {
        this.directory = directory.replaceAll("/+$", "");
        this.account = account;
        this.limit = limit;
    }

    String directory() {
        return directory;
    }

    /** Lecture ; avec le compte du responsable si {@code withAccount}. */
    HttpResponse<String> get(String path, boolean withAccount) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(directory + path)).GET();
        return send(withAccount ? authorized(request) : request, "Lecture");
    }

    /**
     * Lecture d'une liste de l'annuaire, avec le compte du responsable s'il est connu (lecture réservée) ; sans compte
     * sinon, pour un annuaire en lecture libre.
     */
    HttpResponse<String> read(String path) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(directory + path)).GET();
        String known;
        try {
            known = account.get();
        } catch (RuntimeException e) {
            known = null;
        }
        return send(known == null ? request : authorized(request, known), "Lecture");
    }

    /** Dépôt d'un document signé, avec le compte du responsable. */
    HttpResponse<String> post(String path, SignedDocument document) throws IOException {
        return send(authorized(HttpRequest.newBuilder(URI.create(directory + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(document.toJson()))), "Publication");
    }

    /** Vrai si l'annuaire a accepté le document déposé : nouveau (201), ou déjà publié à l'identique (200). */
    static boolean accepted(HttpResponse<String> response) {
        return response.statusCode() == 201 || response.statusCode() == 200;
    }

    /** Suppression, avec le compte du responsable. */
    HttpResponse<String> delete(String path) throws IOException {
        return send(authorized(HttpRequest.newBuilder(URI.create(directory + path)).DELETE()), "Suppression");
    }

    /**
     * Versions du protocole que la box annonce dans son dernier compte rendu, signé par elle (vérifié avec la clé de
     * son entrée) ; {@code null} sans compte rendu lisible ou sans versions : l'entrée garde alors les siennes.
     */
    List<String> reportedProtocols(BoxEntry entry) throws IOException {
        return report(entry).filter(r -> !r.protocols().isEmpty()).map(ConfigurationReport::protocols).orElse(null);
    }

    /**
     * Dernier compte rendu de cette box, vérifié avec la clé de son entrée ; vide s'il n'y en a pas, ou s'il est altéré
     * ou signé par une autre box.
     */
    Optional<ConfigurationReport> report(BoxEntry entry) throws IOException {
        HttpResponse<String> response = get("/directory/v1/configurations/reports/" + entry.boxId(), true);
        if (response.statusCode() != 200) {
            return Optional.empty();
        }
        try {
            return Optional.of(ConfigurationReport.verify(SignedDocument.fromJson(response.body()),
                    id -> id.equals(entry.boxId()) ? Optional.of(entry.signingKey())
                            : Optional.empty()));
        } catch (RuntimeException e) {
            return Optional.empty(); // compte rendu altéré ou d'une autre box : ignoré
        }
    }

    /**
     * Entrée publiée de cette box, vérifiée avec la clé de l'organisation ; vide si elle n'en a pas.
     *
     * @throws DirectoryException si l'entrée n'est pas signée par cette organisation, ou si l'annuaire refuse la lecture
     */
    Optional<BoxEntry> publishedEntry(UUID boxId, String organization, HybridPublicKey organizationKey)
            throws IOException {
        HttpResponse<String> current = get("/directory/v1/entries/" + boxId, false);
        if (current.statusCode() == 404) {
            return Optional.empty();
        }
        if (current.statusCode() != 200) {
            throw new DirectoryException("Lecture de l'entrée de la box " + boxId + " refusée (HTTP "
                    + current.statusCode() + ")");
        }
        BoxEntry entry = new EntryVerifier(organization, organizationKey, SerialMemory.inMemory(),
                Clock.systemUTC()).verify(SignedDocument.fromJson(current.body())).entry();
        if (!entry.boxId().equals(boxId)) {
            throw new DirectoryException("Entrée d'une autre box servie pour " + boxId);
        }
        return Optional.of(entry);
    }

    /**
     * Numéro de la prochaine entrée de cette box : 1, ou le suivant de son entrée publiée, vérifiée comme par
     * {@link #publishedEntry}. Un numéro falsifié, presque maximal, rendrait la box impossible à révoquer.
     */
    long nextSerial(UUID boxId, String organization, HybridPublicKey organizationKey) throws IOException {
        return publishedEntry(boxId, organization, organizationKey).map(entry -> entry.serial() + 1).orElse(1L);
    }

    private HttpRequest.Builder authorized(HttpRequest.Builder request) {
        return authorized(request, account.get());
    }

    private static HttpRequest.Builder authorized(HttpRequest.Builder request, String account) {
        return request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(account
                .getBytes(StandardCharsets.UTF_8)));
    }

    private HttpResponse<String> send(HttpRequest.Builder request, String what) throws IOException {
        HttpRequest sent = request.build();
        HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECTION).build();
        try {
            return http.sendAsync(sent, HttpResponse.BodyHandlers.ofString()).get(limit.toMillis(),
                    TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException(what + " : pas de réponse complète de l'annuaire après " + limit.toSeconds() + " s"
                    + (sent.method().equals("GET") ? "" : " ; il a pu la recevoir, vérifier avant de recommencer"), e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException cause ? cause : new IOException(what + " en échec", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(what + " interrompue", e);
        } finally {
            http.shutdownNow(); // sans attendre une réponse qui ne vient pas
        }
    }
}
