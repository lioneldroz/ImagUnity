package com.imagunity.transport.iu.relay;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.protocol.Codec;
import com.imagunity.protocol.SignedRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Échanges HTTP avec un relais, communs à IU-FILE et IU-MSG : requêtes signées, réponses limitées en taille et
 * surveillées, refus du relais. Erreurs réseau en {@link IOException} (à réessayer), refus en
 * {@link RelayRefusedException}.
 */
public final class RelayHttp {

    private final HttpClient http;
    private final Clock clock;
    private final Duration timeout;

    /** @param timeout délai d'une requête simple, jusqu'aux en-têtes de sa réponse */
    public RelayHttp(HttpClient http, Clock clock, Duration timeout) {
        this.http = http;
        this.clock = clock;
        this.timeout = timeout;
    }

    // --- Requêtes signées ---

    /**
     * Requête de dépôt, signée par l'identité de la box. La méthode et le corps, qui sont signés, restent à poser par
     * l'appelant.
     */
    public HttpRequest.Builder deposit(URI relay, String method, String path, byte[] body, UUID boxId,
                                       HybridKeyPair identity) {
        SignedRequest signed = SignedRequest.of(method, path, body, clock.instant());
        return request(relay + path, timeout, signed, boxId.toString(), signed.signDeposit(identity));
    }

    /** Requête sur un morceau ou une file, signée par la clé de son identifiant {@code id} ; sinon comme un dépôt. */
    public HttpRequest.Builder capability(URI relay, String method, String path, byte[] body, String id,
                                          PrivateKey key) {
        SignedRequest signed = SignedRequest.of(method, path, body, clock.instant());
        return request(relay + path, timeout, signed, id, signed.signCapability(key));
    }

    /** Lecture ({@code GET}) en attente longue : le relais répond au plus tard après {@code wait}. */
    public HttpRequest.Builder longPoll(URI relay, String path, String id, PrivateKey key, Duration wait) {
        SignedRequest signed = SignedRequest.of("GET", path, null, clock.instant());
        return request(relay + path + "?wait=" + wait.toSeconds(), wait.plusSeconds(60), signed, id,
                signed.signCapability(key)).GET();
    }

    private static HttpRequest.Builder request(String url, Duration timeout, SignedRequest signed, String keyId,
                                               String signature) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .header(SignedRequest.KEY_ID, keyId)
                .header(SignedRequest.TIMESTAMP, Long.toString(signed.timestamp()))
                .header(SignedRequest.REQUEST_ID, signed.requestId())
                .header(SignedRequest.SIGNATURE, signature);
    }

    // --- Envoi et réponses ---

    /** Réponse lue en entier. */
    public record Response(int status, byte[] body) {
    }

    /** Envoie une requête à réponse courte ; tout autre code que {@code expected} est un refus. */
    public byte[] send(HttpRequest request, int expected) throws IOException {
        Response response = exchange(request, MAX_SMALL_RESPONSE);
        if (response.status() != expected) {
            throw refused(response.status(), response.body());
        }
        return response.body();
    }

    /** Réponse lue au plus jusqu'à {@code limit} octets (relais hostile : pas d'épuisement de la mémoire). */
    public Response exchange(HttpRequest request, int limit) throws IOException {
        HttpResponse<InputStream> response = open(request);
        try (InputStream in = response.body()) {
            return new Response(response.statusCode(), bounded(in, limit));
        }
    }

    /** Envoie la requête et rend la réponse dès ses en-têtes ; l'appelant lit et ferme le corps. */
    public HttpResponse<InputStream> open(HttpRequest request) throws IOException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Requête interrompue", e);
        }
    }

    /** Inactivité admise pendant la réception d'un corps de réponse, au-delà de laquelle la connexion est coupée. */
    static volatile Duration idleTimeout = Duration.ofSeconds(60);
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    /** Relais muet : la connexion est abandonnée, sans reprise sur le même relais. */
    public static final class Stalled extends IOException {
        Stalled(Duration idle) {
            super("Relais muet depuis " + idle.toMillis() + " ms");
        }
    }

    /** Réponse courte du relais (JSON, refus) : au-delà, elle est refusée. */
    public static final int MAX_SMALL_RESPONSE = 64 * 1024;

    /**
     * Lit au plus {@code limit} octets ; au-delà, le relais répond anormalement (relais hostile qui tenterait
     * d'épuiser la mémoire de la box) : la lecture est abandonnée. Elle l'est aussi si le corps n'arrive plus.
     */
    public static byte[] bounded(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        copyWatched(in, body, limit, "Réponse du relais trop longue (plus de " + limit + " octets)");
        return body.toByteArray();
    }

    /**
     * Copie le corps reçu, en le fermant s'il ne progresse plus pendant {@link #idleTimeout} : le délai d'une requête
     * ne couvre que l'arrivée des en-têtes, et un relais disparu sans fermer la connexion bloquerait la lecture.
     */
    public static void copyWatched(InputStream body, ByteArrayOutputStream received, int limit, String tooLong)
            throws IOException {
        long idle = idleTimeout.toNanos();
        Thread reader = Thread.currentThread();
        AtomicLong last = new AtomicLong(System.nanoTime());
        AtomicBoolean stalled = new AtomicBoolean();
        AtomicBoolean done = new AtomicBoolean();
        long period = Math.max(100, idleTimeout.toMillis() / 4);
        ScheduledFuture<?> watch = WATCHDOG.scheduleAtFixedRate(() -> {
            synchronized (done) {
                if (!done.get() && System.nanoTime() - last.get() > idle && stalled.compareAndSet(false, true)) {
                    reader.interrupt(); // la lecture attend des données : réveillée par l'interruption
                    try {
                        body.close();
                    } catch (IOException e) {
                        // fermeture au mieux
                    }
                }
            }
        }, period, period, TimeUnit.MILLISECONDS);
        try {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = body.read(buffer)) >= 0) {
                if (received.size() + n > limit) {
                    throw new IOException(tooLong);
                }
                received.write(buffer, 0, n);
                last.set(System.nanoTime());
            }
        } catch (IOException e) {
            if (!stalled.get()) {
                throw e;
            }
        } finally {
            watch.cancel(false);
            synchronized (done) {
                done.set(true);
            }
            if (stalled.get()) {
                Thread.interrupted(); // interruption due au chien de garde seulement
            }
        }
        if (stalled.get()) {
            throw new Stalled(idleTimeout);
        }
    }

    /**
     * Lit une réponse JSON du relais. Illisible ou incomplète (page HTML d'un proxy, par exemple), elle vaut une erreur
     * réseau : {@link IOException}, à réessayer.
     */
    public static <T> T parse(byte[] body, Function<JsonNode, T> reader) throws IOException {
        try {
            return reader.apply(Codec.json().readTree(body));
        } catch (RuntimeException e) {
            throw new IOException("Réponse illisible du relais : " + Retry.reason(e), e);
        }
    }

    /** Refus du relais, avec le détail de sa réponse (problème JSON) quand il est lisible. */
    public static RelayRefusedException refused(int status, byte[] body) {
        Function<byte[], String> detail = bytes -> {
            try {
                JsonNode node = Codec.json().readTree(bytes);
                return node.path("detail").asString(new String(bytes, StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        };
        return new RelayRefusedException(status, detail.apply(body).strip());
    }
}
