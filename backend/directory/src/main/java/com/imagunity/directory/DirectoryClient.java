package com.imagunity.directory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Lecture du service d'annuaire. Lecture réservée : chaque lecture est signée par l'identité du lecteur
 * ({@link #readAs}) ou faite avec un compte ({@link #account}). Lecture par différence : les entrées (et celles d'un
 * partenaire) sont lues depuis le dernier curseur, et entièrement au premier passage, après
 * {@link #resetCursors}, et au moins une fois par jour.
 */
public final class DirectoryClient {

    /** Délai au-delà duquel une lecture complète remplace la lecture par différence. */
    static final Duration FULL_READ = Duration.ofHours(24);

    /** Réponse du service : organisation, entrée courante de chaque box, et curseur s'il a été demandé. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record EntriesResponse(String organization, List<SignedDocument> entries, Long cursor) {
    }

    /** Réponse de {@code GET /directory/v1/configurations}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ConfigurationsResponse(String organization, List<SignedDocument> configurations) {
    }

    /** Réponse de {@code GET /directory/v1/recognitions}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RecognitionsResponse(String organization, List<SignedDocument> recognitions) {
    }

    /**
     * Reprise d'une liste d'entrées.
     *
     * @param next     curseur rendu par la dernière lecture
     * @param fullRead date de la dernière lecture complète
     */
    private record Cursor(long next, Instant fullRead) {
    }

    private volatile SignedRead reader;
    private volatile String account;
    private volatile Supplier<Instant> now = Instant::now;
    /** Où reprendre chaque liste d'entrées, par chemin. */
    private final Map<String, Cursor> cursors = new ConcurrentHashMap<>();

    private final URI reports;
    private final URI enrollments;
    private final String base;
    private final HttpClient http;
    private final Duration timeout;

    public DirectoryClient(URI directory, Duration timeout) {
        String base = directory.toString().replaceAll("/+$", "");
        this.reports = URI.create(base + "/directory/v1/configurations/reports");
        this.enrollments = URI.create(base + "/directory/v1/enrollment-requests");
        this.base = base;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** Lectures signées par ce lecteur (box enrôlée, ou service d'annuaire d'un partenaire). */
    public DirectoryClient readAs(SignedRead reader) {
        this.reader = reader;
        return this;
    }

    /** Lectures faites avec ce compte ({@code utilisateur:mot de passe}) : relais, outil du responsable ; ignoré vide. */
    public DirectoryClient account(String account) {
        // Sans mot de passe (« lecteur: », variable d'environnement vide) : pas de compte, plutôt qu'un refus.
        this.account = account == null || account.isBlank() || account.endsWith(":") ? null : account;
        return this;
    }

    /** Horloge des lectures signées et des lectures complètes (essais). */
    DirectoryClient clock(Supplier<Instant> now) {
        this.now = now;
        return this;
    }

    /** La prochaine lecture des entrées (et de celles des partenaires) sera complète. */
    public void resetCursors() {
        cursors.clear();
    }

    /**
     * Fait ces lectures et enregistre ce qu'elles rendent. En cas d'échec (base indisponible), la prochaine lecture des
     * entrées sera complète : sinon, celles déjà lues mais pas enregistrées, une révocation peut-être, ne seraient pas
     * relues avant la lecture complète quotidienne.
     */
    public void reading(Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            resetCursors();
            throw e;
        }
    }

    /** Requête vers {@code pathAndQuery}, signée par le lecteur ou faite avec le compte, s'il y en a un. */
    private HttpRequest.Builder authenticated(String pathAndQuery) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + pathAndQuery));
        SignedRead r = reader;
        if (r != null) {
            r.headers(pathAndQuery, now.get()).forEach(request::header);
        } else if (account != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(account
                    .getBytes(StandardCharsets.UTF_8)));
        }
        return request;
    }

    /** Lecture authentifiée (signature ou compte) de {@code pathAndQuery}. */
    private Reply get(String pathAndQuery, String what) {
        return send(authenticated(pathAndQuery).timeout(timeout).build(), what);
    }

    /**
     * Entrées publiées, non vérifiées : à faire passer par {@link LocalDirectory#synchronize}.
     *
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public List<SignedDocument> fetch() {
        String path = "/directory/v1/entries";
        Cursor from = resumeFrom(path);
        Reply response = getSince(path, from, "Lecture de l'annuaire");
        if ((response.statusCode() == 401 || response.statusCode() == 403) && reader != null
                && !reader.reader().startsWith(SignedRead.ORGANIZATION)) {
            // Box pas encore enrôlée (lecture réservée) : elle ne lit que sa propre entrée, publique.
            Reply own = send(HttpRequest.newBuilder(URI.create(base + path + "/" + reader.reader()))
                    .timeout(timeout).build(), "Lecture de l'entrée de la box");
            if (own.statusCode() == 404) {
                return List.of();
            }
            requireOk(own, "");
            return List.of(SignedDocument.fromJson(own.body()));
        }
        requireOk(response, "");
        return entries(path, from, Json.read(response.body(), EntriesResponse.class, "Réponse de l'annuaire"));
    }

    /**
     * Où reprendre cette liste ; {@code null} si elle est à lire en entier : jamais lue, ou pas en entier depuis
     * {@link #FULL_READ}.
     */
    private Cursor resumeFrom(String path) {
        Cursor cursor = cursors.get(path);
        return cursor == null || !now.get().isBefore(cursor.fullRead().plus(FULL_READ)) ? null : cursor;
    }

    private Reply getSince(String path, Cursor from, String what) {
        return get(path + "?since=" + (from == null ? 0 : from.next()), what);
    }

    /** Entrées reçues ; retient où reprendre la lecture. */
    private List<SignedDocument> entries(String path, Cursor from, EntriesResponse body) {
        if (body.cursor() == null) {
            cursors.remove(path);
        } else {
            cursors.put(path, new Cursor(body.cursor(), from == null ? now.get() : from.fullRead()));
        }
        return withoutNulls(body.entries());
    }

    /** @throws TrustException si la réponse n'est pas 200, avec cette précision en fin de message */
    private static void requireOk(Reply response, String detail) {
        if (response.statusCode() != 200) {
            throw new TrustException("Annuaire : réponse HTTP " + response.statusCode() + detail);
        }
    }

    /**
     * Documents de configuration centralisée publiés, non vérifiés : la box les vérifie avec la clé épinglée du
     * responsable.
     *
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public List<SignedDocument> fetchConfigurations() {
        Reply response = get("/directory/v1/configurations", "Lecture des configurations");
        requireOk(response, " à la lecture des configurations");
        ConfigurationsResponse body = Json.read(response.body(), ConfigurationsResponse.class,
                "Réponse de l'annuaire (configurations)");
        return withoutNulls(body.configurations());
    }

    /**
     * Dernière demande d'essai déposée pour cette box, non vérifiée ; vide s'il n'y en a pas, ou si l'annuaire est
     * antérieur aux demandes d'essai (404).
     *
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public Optional<SignedDocument> fetchTestRequest(UUID boxId) {
        Reply response = get("/directory/v1/test-requests/" + boxId, "Lecture de la demande d'essai");
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        requireOk(response, " à la lecture de la demande d'essai");
        return Optional.of(SignedDocument.fromJson(response.body()));
    }

    /** Flux muet plus longtemps (l'annuaire envoie un battement toutes les 25 s) : coupé, puis rouvert. */
    static final Duration EVENTS_IDLE = Duration.ofSeconds(90);
    private volatile Duration eventsIdle = EVENTS_IDLE;

    /** Délai de silence au-delà duquel le flux est coupé (essais). */
    DirectoryClient eventsIdle(Duration idle) {
        this.eventsIdle = idle;
        return this;
    }

    /**
     * Écoute le flux d'événements de l'annuaire (Server-Sent Events), ouvert par la box : chaque événement est un simple
     * signal de réveil (son nom et son texte), qui n'est cru pour rien d'autre ; la box relit alors l'annuaire et
     * vérifie ce qu'elle y trouve. Bloque jusqu'à la fin du flux.
     *
     * @return faux si l'annuaire n'a pas de flux d'événements (antérieur : 404), vrai si le flux s'est terminé
     * @throws TrustException si l'annuaire est injoignable, refuse le flux ou le coupe en erreur
     */
    public boolean listen(BiConsumer<String, String> onEvent) {
        String path = "/directory/v1/events";
        HttpRequest request = authenticated(path).header("Accept", "text/event-stream").build();
        // Connexion comprise : au moins le délai d'une lecture.
        Duration limit = eventsIdle.compareTo(timeout) > 0 ? eventsIdle : timeout;
        CompletableFuture<HttpResponse<InputStream>> opening = http.sendAsync(request,
                HttpResponse.BodyHandlers.ofInputStream());
        try {
            // Pas de délai sur la requête elle-même : il pourrait couper un flux en cours.
            HttpResponse<InputStream> response = opening.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            try (InputStream in = response.body()) {
                if (response.statusCode() == 404) {
                    return false;
                }
                if (response.statusCode() != 200) {
                    throw new TrustException("Annuaire : réponse HTTP " + response.statusCode()
                            + " au flux d'événements");
                }
                EventStream.read(in, eventsIdle, onEvent);
                return true;
            }
        } catch (TimeoutException e) {
            opening.cancel(true);
            throw new TrustException("Flux d'événements sans réponse après " + limit.toSeconds() + " s", e);
        } catch (ExecutionException e) {
            throw failure(e.getCause());
        } catch (IOException e) {
            throw new TrustException("Flux d'événements coupé : " + reason(e), e);
        } catch (InterruptedException e) {
            opening.cancel(true);
            Thread.currentThread().interrupt();
            throw new TrustException("Flux d'événements interrompu", e);
        }
    }

    /**
     * Reconnaissances de partenaires publiées par le responsable (fédération), non vérifiées : à faire passer par
     * {@link LocalDirectory#synchronizeRecognitions}. Un service d'annuaire antérieur à la fédération (404) n'en a
     * aucune.
     *
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public List<SignedDocument> fetchRecognitions() {
        Reply response = get("/directory/v1/recognitions", "Lecture des reconnaissances");
        if (response.statusCode() == 404) {
            return List.of(); // service d'annuaire antérieur à la fédération
        }
        requireOk(response, " à la lecture des reconnaissances");
        return withoutNulls(Json.read(response.body(), RecognitionsResponse.class,
                "Réponse de l'annuaire (reconnaissances)").recognitions());
    }

    /**
     * Entrées d'un partenaire reconnu, relayées par l'annuaire de l'organisation, non vérifiées : à faire passer par
     * {@link LocalDirectory#synchronizePartner}.
     *
     * @param partner empreinte de la clé du partenaire
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public List<SignedDocument> fetchPartnerEntries(String partner) {
        if (!partner.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Empreinte de partenaire mal formée");
        }
        String path = "/directory/v1/partners/" + partner + "/entries";
        Cursor from = resumeFrom(path);
        Reply response = getSince(path, from, "Lecture des entrées du partenaire");
        requireOk(response, " à la lecture des entrées du partenaire");
        return entries(path, from, Json.read(response.body(), EntriesResponse.class,
                "Réponse de l'annuaire (entrées du partenaire)"));
    }

    /**
     * Preuve de fraîcheur de l'annuaire, non vérifiée : à faire passer par {@link LocalDirectory#synchronizeFreshness}.
     * Vide si l'annuaire n'en publie pas (404).
     *
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public Optional<Freshness> fetchFreshness() {
        return freshness("/directory/v1/freshness");
    }

    /**
     * Preuve de fraîcheur d'un partenaire reconnu, relayée par l'annuaire de l'organisation ; vide si aucune.
     *
     * @param partner empreinte de la clé du partenaire
     * @throws TrustException si l'annuaire est injoignable ou répond mal
     */
    public Optional<Freshness> fetchPartnerFreshness(String partner) {
        if (!partner.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Empreinte de partenaire mal formée");
        }
        return freshness("/directory/v1/partners/" + partner + "/freshness");
    }

    private Optional<Freshness> freshness(String path) {
        Reply response = get(path, "Lecture de la preuve de fraîcheur");
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        requireOk(response, " à la lecture de la preuve de fraîcheur");
        return Optional.of(Freshness.fromJson(response.body()));
    }

    /**
     * Envoie le compte rendu de configuration de cette box (signé par elle).
     *
     * @throws TrustException si l'annuaire est injoignable ou refuse le compte rendu
     */
    public void report(SignedDocument report) {
        Reply response = send(HttpRequest.newBuilder(reports).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(report.toJson())).build(), "Compte rendu");
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new TrustException("Compte rendu refusé par l'annuaire (HTTP " + response.statusCode() + ") : "
                    + response.body());
        }
    }

    /**
     * Transmet la demande d'enrôlement de la box au service d'annuaire, où elle attend la signature du responsable.
     *
     * @return faux si l'annuaire répond que la box est déjà enrôlée
     * @throws TrustException si l'annuaire est injoignable ou refuse la demande
     */
    public boolean submitEnrollment(EnrollmentSubmission submission) {
        Reply response = send(HttpRequest.newBuilder(enrollments).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(submission.toJson())).build(), "Demande d'enrôlement");
        if (response.statusCode() == 409) {
            return false;
        }
        if (response.statusCode() != 202) {
            throw new TrustException("Demande d'enrôlement refusée par l'annuaire (HTTP " + response.statusCode()
                    + ") : " + response.body());
        }
        return true;
    }

    /** Cause lisible d'une erreur réseau : certaines (connexion refusée…) n'ont pas de message. */
    static String reason(IOException e) {
        return e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage()
                : "connexion impossible (" + e.getClass().getSimpleName() + ")";
    }

    /** Réponse lue avec une limite. */
    private record Reply(int statusCode, String body) {
    }

    /**
     * Plus longue réponse lue : un annuaire compromis ou un intermédiaire ne peut pas épuiser la mémoire de la box
     * (une entrée fait quelques kilo-octets : de quoi lire plusieurs milliers de box).
     */
    static final int MAX_RESPONSE = 32 * 1024 * 1024;

    /** Temps laissé à une réponse complète, en nombre de délais de lecture : ni silence sans fin, ni goutte à goutte. */
    private static final int WHOLE_RESPONSE = 6;

    private Reply send(HttpRequest request, String what) {
        CompletableFuture<HttpResponse<InputStream>> exchange = http.sendAsync(request,
                HttpResponse.BodyHandlers.ofInputStream());
        CompletableFuture<Reply> reply = exchange.thenApplyAsync(r -> read(r, what), Thread::startVirtualThread);
        Duration limit = timeout.multipliedBy(WHOLE_RESPONSE);
        try {
            if (Thread.interrupted()) {
                throw new InterruptedException(); // même si la réponse est déjà là
            }
            return reply.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            exchange.thenAccept(DirectoryClient::abandon);
            throw new TrustException("Annuaire injoignable : réponse interrompue, pas complète après "
                    + limit.toSeconds() + " s", e);
        } catch (ExecutionException e) {
            throw failure(e.getCause());
        } catch (InterruptedException e) {
            exchange.thenAccept(DirectoryClient::abandon);
            Thread.currentThread().interrupt();
            throw new TrustException(what + " interrompu(e)", e);
        }
    }

    private static Reply read(HttpResponse<InputStream> response, String what) {
        try (InputStream in = response.body()) {
            byte[] body = in.readNBytes(MAX_RESPONSE + 1);
            if (body.length > MAX_RESPONSE) {
                throw new TrustException(what + " : réponse de l'annuaire trop longue");
            }
            return new Reply(response.statusCode(), new String(body, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Ferme la réponse, ce qui arrête sa lecture en cours et rend la connexion. */
    private static void abandon(HttpResponse<InputStream> response) {
        try {
            response.body().close();
        } catch (IOException e) {
            // déjà fermée
        }
    }

    private static RuntimeException failure(Throwable cause) {
        return switch (cause) {
            case TrustException e -> e;
            case UncheckedIOException e -> failure(e.getCause());
            case IOException e -> new TrustException("Annuaire injoignable : " + reason(e), e);
            default -> new TrustException("Annuaire injoignable : " + cause.getMessage(), cause);
        };
    }

    /** Documents publiés, sans les éléments vides d'une réponse mal formée (écartés comme invalides). */
    private static List<SignedDocument> withoutNulls(List<SignedDocument> documents) {
        return documents == null ? List.of() : documents.stream().filter(Objects::nonNull).toList();
    }
}
