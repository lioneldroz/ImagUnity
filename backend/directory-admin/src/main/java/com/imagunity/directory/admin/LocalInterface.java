package com.imagunity.directory.admin;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Interface locale du responsable : une page servie sur 127.0.0.1 par son outil, qui liste les demandes
 * d'enrôlement en attente dans l'annuaire et les fait valider (signature sur ce poste, puis publication) ou refuser.
 *
 * <p>La clé de l'organisation et sa phrase de passe ne quittent jamais ce poste : la page ne fait que transmettre la
 * phrase à ce serveur local, qui signe. Seuls l'entrée signée et le refus partent vers l'annuaire.
 *
 * <p>Protections : écoute sur la boucle locale uniquement ; jeton tiré au démarrage, transmis dans le fragment de
 * l'adresse (jamais envoyé sur le réseau) et exigé dans l'en-tête {@code X-Jeton} de chaque appel ; en-tête
 * {@code Host} vérifié (rebinding DNS) ; page sans script tiers ni cadre ({@code Content-Security-Policy}).
 */
final class LocalInterface implements AutoCloseable {

    /** Durée sans usage après laquelle la clé gardée en mémoire est oubliée. */
    static final Duration KEEP = InterfaceSession.KEEP;
    static final int MAX_BODY = 16 * 1024;
    private static final Map<String, String> FILES = Map.of(
            "/", "index.html",
            "/interface.js", "interface.js",
            "/interface.css", "interface.css");

    private final Path keys;
    private final Path codesFile;
    private final DirectoryCalls calls;
    private final long days;
    private final Clock clock;
    private final PrintStream out;
    private final Accounts accounts;
    private final InterfaceSession session;
    private final PartnerTab partners;
    private final BoxTab boxes;
    private final EnrollmentTab enrollments;
    private final ConfigurationTab settings;
    private final BackupTab backup;
    private final StartupTab startup;
    private final HttpServer server;
    private final String token;
    private final CountDownLatch closed = new CountDownLatch(1);

    /**
     * Compte de dépôt sur l'annuaire : fourni au lancement (option {@code --compte} ou variable d'environnement), ou
     * saisi dans la page et gardé en mémoire pour la session seulement.
     */
    static final class Accounts {
        private final String fixed;
        private final boolean external;
        private volatile String typed;

        /** @param fixed compte fourni au lancement, ou {@code null} : à saisir dans la page */
        Accounts(String fixed) {
            this(fixed, false);
        }

        private Accounts(String fixed, boolean external) {
            this.fixed = fixed == null || !fixed.contains(":") ? null : fixed;
            this.external = external;
        }

        /** Compte géré hors de l'interface (par celui qui fournit les appels à l'annuaire). */
        static Accounts external() {
            return new Accounts(null, true);
        }

        String get() {
            if (fixed != null) {
                return fixed;
            }
            String t = typed;
            if (t == null) {
                throw new Refusal(401, "Compte de dépôt de l'annuaire à saisir : onglet « Démarrage », étape 3");
            }
            return t;
        }

        /** Retient ce compte, saisi dans la page, pour la session. */
        void type(String account) {
            typed = account;
        }

        /** {@code fourni}, {@code saisi} ou {@code requis}. */
        String state() {
            return fixed != null || external ? "fourni" : typed != null ? "saisi" : "requis";
        }
    }

    /** Refus à renvoyer à la page, avec son statut HTTP. */
    static final class Refusal extends RuntimeException {
        final int status;

        Refusal(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private LocalInterface(Path keys, Path codesFile, DirectoryCalls calls, long days, int port, Clock clock,
                           PrintStream out, char[] environmentPassphrase, Accounts accounts) throws IOException {
        this.keys = keys;
        this.codesFile = codesFile;
        this.calls = calls;
        this.days = days;
        this.clock = clock;
        this.out = out;
        this.accounts = accounts;
        this.session = new InterfaceSession(keys, calls, clock, environmentPassphrase);
        this.partners = new PartnerTab(session, days, clock, out);
        this.boxes = new BoxTab(session, calls, days, clock, out);
        this.enrollments = new EnrollmentTab(session, codesFile, calls, days, clock, out);
        this.settings = new ConfigurationTab(session, calls, clock, out);
        this.backup = new BackupTab(session, keys, codesFile, clock, out);
        this.startup = new StartupTab(session, keys, calls, accounts, backup, days, clock, out);
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        this.token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    /**
     * Démarre l'interface.
     *
     * @param environmentPassphrase phrase de passe de {@code IMAGUNITY_PHRASE_ORGANISATION}, ou {@code null}
     */
    static LocalInterface start(Path keys, Path codesFile, DirectoryCalls calls, long days, int port, Clock clock,
                                PrintStream out, char[] environmentPassphrase) throws IOException {
        return new LocalInterface(keys, codesFile, calls, days, port, clock, out, environmentPassphrase,
                Accounts.external());
    }

    /**
     * Démarre l'interface, avec un compte de dépôt fourni ou à saisir dans la page ({@code calls} doit le lire dans
     * {@code accounts}). Sans clé de l'organisation, la page propose de la créer.
     */
    static LocalInterface start(Path keys, Path codesFile, DirectoryCalls calls, long days, int port, Clock clock,
                                PrintStream out, char[] environmentPassphrase, Accounts accounts) throws IOException {
        return new LocalInterface(keys, codesFile, calls, days, port, clock, out, environmentPassphrase, accounts);
    }

    static Path publicFile(Path keys) {
        return Path.of(keys + ".pub.json");
    }

    /** Vrai une fois la clé de l'organisation créée ou trouvée. */
    boolean initialized() {
        return session.initialized();
    }

    /** Adresse à ouvrir dans le navigateur de ce poste, jeton compris (dans le fragment). */
    URI url() {
        return URI.create("http://127.0.0.1:" + port() + "/#jeton=" + token);
    }

    int port() {
        return server.getAddress().getPort();
    }

    String token() {
        return token;
    }

    /** Attend l'arrêt demandé depuis la page. */
    void awaitClose() throws InterruptedException {
        closed.await();
    }

    @Override
    public void close() {
        session.forget();
        server.stop(0);
        closed.countDown();
    }

    // --- HTTP ---

    private void handle(HttpExchange exchange) throws IOException {
        boolean quit = false;
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("X-Frame-Options", "DENY");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; form-action 'none'");
            String host = exchange.getRequestHeaders().getFirst("Host");
            if (!("127.0.0.1:" + port()).equals(host) && !("localhost:" + port()).equals(host)) {
                send(exchange, 403, "text/plain", "Adresse inattendue");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (!path.startsWith("/api/")) {
                String file = FILES.get(path);
                if (file == null || !method.equals("GET")) {
                    send(exchange, 404, "text/plain", "Introuvable");
                    return;
                }
                try (InputStream in = LocalInterface.class.getResourceAsStream("interface/" + file)) {
                    send(exchange, 200, file.endsWith(".html") ? "text/html" : file.endsWith(".js")
                            ? "text/javascript" : "text/css", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
                return;
            }
            String presented = exchange.getRequestHeaders().getFirst("X-Jeton");
            if (presented == null || !MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                send(exchange, 401, "application/json", error("Jeton absent ou incorrect : rouvrir l'adresse "
                        + "affichée par l'outil"));
                return;
            }
            JsonNode body = null;
            if (method.equals("POST")) {
                String type = exchange.getRequestHeaders().getFirst("Content-Type");
                if (type == null || !type.startsWith("application/json")) {
                    send(exchange, 415, "application/json", error("Corps JSON attendu"));
                    return;
                }
                byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
                if (bytes.length > MAX_BODY) {
                    exchange.getRequestBody().skip(1 << 20);
                    send(exchange, 413, "application/json", error("Corps trop long"));
                    return;
                }
                try {
                    body = bytes.length == 0 ? Json.MAPPER.createObjectNode()
                            : Json.MAPPER.readTree(new String(bytes, StandardCharsets.UTF_8));
                } catch (JacksonException e) {
                    send(exchange, 400, "application/json", error("Corps JSON illisible"));
                    return;
                }
            }
            Object result;
            try {
                result = dispatch(method + " " + path, body);
            } catch (Refusal e) {
                send(exchange, e.status, "application/json", error(e.getMessage()));
                return;
            } catch (PublishedDirectory.ReadRefused e) {
                send(exchange, 502, "application/json", error(e.getMessage()));
                return;
            } catch (DirectoryException | IllegalArgumentException e) {
                send(exchange, 422, "application/json", error(e.getMessage()));
                return;
            } catch (IOException e) {
                send(exchange, 502, "application/json", error("Annuaire injoignable (" + calls.directory() + ") : "
                        + e.getMessage()));
                return;
            }
            send(exchange, 200, "application/json", Json.write(result));
            quit = path.equals("/api/quitter");
        }
        if (quit) {
            // Après l'envoi complet de la réponse : la page apprend que l'interface s'arrête.
            Thread.ofPlatform().start(this::close);
        }
    }

    /** Appels permis avant la création de l'organisation. */
    private static final Set<String> BEFORE_CREATION = Set.of("GET /api/etat",
            "GET /api/demarrage", "POST /api/organisation", "POST /api/compte", "POST /api/quitter");

    private Object dispatch(String call, JsonNode body) throws IOException {
        if (!initialized() && !BEFORE_CREATION.contains(call)) {
            throw new Refusal(409, "Organisation pas encore créée : onglet « Démarrage », étape 1");
        }
        return switch (call) {
            case "GET /api/etat" -> startup.state();
            case "GET /api/demarrage" -> startup.startup();
            case "POST /api/organisation" -> startup.createOrganization(body);
            case "POST /api/compte" -> startup.typeAccount(body);
            case "GET /api/cle-publique" -> Map.of("nom", publicFile(keys).getFileName().toString(), "contenu",
                    Files.readString(publicFile(keys)));
            case "POST /api/fraicheur" -> startup.delegateFreshness(body);
            case "POST /api/sauvegarde" -> backup.backup();
            case "GET /api/configurations" -> settings.configurations();
            case "POST /api/configuration" -> settings.publishConfiguration(body);
            case "POST /api/configuration/essai" -> settings.tryConfiguration(body);
            case "POST /api/essai-connexion" -> settings.requestTest(body);
            case "GET /api/demandes" -> enrollments.pending();
            case "POST /api/valider" -> enrollments.validate(body);
            case "POST /api/refuser" -> enrollments.refuse(body);
            case "GET /api/box" -> boxes.boxes();
            case "POST /api/renouveler" -> boxes.renew(body);
            case "POST /api/revoquer" -> boxes.revoke(body);
            case "GET /api/codes" -> enrollments.codes();
            case "POST /api/codes" -> enrollments.createCode(body);
            case "POST /api/codes/retirer" -> enrollments.removeCode(body);
            case "GET /api/partenaires" -> partners.partners();
            case "POST /api/partenaires/cle" -> partners.partnerKey(body);
            case "POST /api/partenaires" -> partners.recognize(body);
            case "POST /api/partenaires/renouveler" -> partners.renewRecognition(body);
            case "POST /api/partenaires/revoquer" -> partners.revokeRecognition(body);
            case "POST /api/oublier" -> {
                session.forget();
                yield startup.state();
            }
            case "POST /api/quitter" -> Map.of("message", "Interface arrêtée : vous pouvez fermer cette page");
            default -> throw new Refusal(404, "Appel inconnu : " + call);
        };
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String error(String message) {
        return Json.write(Map.of("erreur", message));
    }


}
