package com.imagunity.directory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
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

    /** Fichiers de la clé de fraîcheur déléguée, rangés à côté de la clé de l'organisation. */
    private Path freshnessKey() {
        return keys.toAbsolutePath().resolveSibling("fraicheur.json");
    }

    private Path delegationFile() {
        return keys.toAbsolutePath().resolveSibling("delegation.json");
    }

    /** Vrai une fois la clé de l'organisation créée ou trouvée. */
    boolean initialized() {
        return session.publicKey() != null;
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
            case "GET /api/etat" -> state();
            case "GET /api/demarrage" -> startup();
            case "POST /api/organisation" -> createOrganization(body);
            case "POST /api/compte" -> typeAccount(body);
            case "GET /api/cle-publique" -> Map.of("nom", publicFile(keys).getFileName().toString(), "contenu",
                    Files.readString(publicFile(keys)));
            case "POST /api/fraicheur" -> delegateFreshness(body);
            case "POST /api/sauvegarde" -> backup();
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
                yield state();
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

    // --- Appels ---

    private Map<String, Object> state() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("initialisee", initialized());
        state.put("annuaire", calls.directory());
        state.put("compte", accounts.state());
        state.put("fichierCle", keys.toAbsolutePath().toString());
        state.put("dossier", keys.toAbsolutePath().getParent().toString());
        if (!initialized()) {
            return state;
        }
        state.put("organisation", session.publicKey().organization());
        state.put("empreinteOrganisation", session.publicKey().key().shortCode());
        state.put("annuaire", calls.directory());
        state.put("validiteJours", days);
        state.put("renouvelerAvantJours", BoxTab.RENEW_BEFORE.toDays());
        state.put("phrase", session.phraseState());
        state.put("sauvegarde", backupState());
        return state;
    }

    // --- Sauvegarde du dossier de l'organisation ---

    /** Trace de la dernière sauvegarde : date et empreinte de chaque fichier copié. */
    private Path backupRecord() {
        return keys.toAbsolutePath().resolveSibling("sauvegarde.json");
    }

    /**
     * Fichiers à sauvegarder : la clé (chiffrée), sa clé publique, les codes d'enrôlement. Pas la clé de fraîcheur, en
     * clair et remplacée chaque mois.
     */
    private List<Path> backupFiles() {
        return Stream.of(keys, publicFile(keys), codesFile).map(Path::toAbsolutePath)
                .filter(Files::isRegularFile).toList();
    }

    /** Date de la dernière sauvegarde, et fichiers modifiés ou créés depuis. */
    private Map<String, Object> backupState() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        Map<String, String> recorded = Map.of();
        Path record = backupRecord();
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
        for (Path file : backupFiles()) {
            String name = file.getFileName().toString();
            if (!Digests.hex(Files.readAllBytes(file)).equals(recorded.get(name))) {
                changed.add(name);
            }
        }
        state.put("modifies", changed);
        state.put("fichiers", backupFiles().stream().map(f -> f.getFileName().toString()).toList());
        return state;
    }

    /**
     * Archive zip des fichiers de l'organisation, à enregistrer sur un support séparé ; la date et l'empreinte des
     * fichiers sont retenues pour le rappel.
     */
    private Map<String, Object> backup() throws IOException {
        if (!initialized()) {
            throw new Refusal(409, "Aucune organisation sur ce poste : rien à sauvegarder");
        }
        Instant now = clock.instant();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Map<String, String> hashes = new LinkedHashMap<>();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Path file : backupFiles()) {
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
        Files.writeString(backupRecord(), Json.MAPPER.writeValueAsString(record));
        String day = now.atZone(ZoneOffset.UTC).toLocalDate().toString();
        out.println("Sauvegarde du dossier de l'organisation remise au navigateur (" + String.join(", ",
                hashes.keySet()) + ")");
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("nom", "imagunity-sauvegarde-" + session.publicKey().organization() + "-" + day + ".zip");
        answer.put("contenu", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        answer.put("sauvegarde", backupState());
        return answer;
    }


    // --- Démarrage : création de l'organisation, vérifications, clé de fraîcheur ---

    /** Crée la clé de l'organisation (équivalent de {@code organisation-creer}), si elle n'existe pas encore. */
    private synchronized Map<String, Object> createOrganization(JsonNode body) throws IOException {
        if (initialized() || Files.exists(keys)) {
            throw new Refusal(409, "L'organisation existe déjà (" + keys.toAbsolutePath() + ") : une seule clé par "
                    + "organisation ; pour repartir de zéro, déplacer d'abord ses fichiers");
        }
        String id = Organization.requireValidId(body.path("organisation").asString("").strip());
        char[] first = body.path("phrase").asString("").toCharArray();
        char[] second = body.path("confirmation").asString("").toCharArray();
        try {
            if (!Arrays.equals(first, second)) {
                throw new Refusal(422, "Les deux saisies de la phrase de passe diffèrent");
            }
            KeyProtection.requireStrong(first);
            HybridKeyPair pair = HybridKeyPair.generate();
            Path dir = keys.toAbsolutePath().getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            KeyFiles.writePrivate(keys, pair, first);
            KeyFiles.writeOrganizationPublic(publicFile(keys), id, pair.publicKey());
            session.created();
            out.println("Organisation « " + id + " » créée depuis l'interface : " + keys.toAbsolutePath()
                    + " ; empreinte " + pair.publicKey().shortCode());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("message", "Organisation « " + id + " » créée. Notez son empreinte et sauvegardez les deux fichiers.");
            r.put("empreinte", pair.publicKey().shortCode());
            r.put("etat", state());
            return r;
        } finally {
            Arrays.fill(first, '\0');
            Arrays.fill(second, '\0');
        }
    }

    /** Vérifie un compte de dépôt saisi dans la page, puis le garde en mémoire pour la session. */
    private Map<String, Object> typeAccount(JsonNode body) throws IOException {
        String user = body.path("utilisateur").asString("").strip();
        String password = body.path("motDePasse").asString("");
        if (user.isEmpty() || user.contains(":") || password.isEmpty()) {
            throw new Refusal(422, "Utilisateur (sans « : ») et mot de passe du compte de dépôt requis");
        }
        String account = user + ":" + password;
        HttpResponse<String> response = new DirectoryCalls(calls.directory(), () -> account)
                .get("/directory/v1/enrollment-requests", true);
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new Refusal(403, "Compte refusé par l'annuaire : vérifier l'utilisateur et le mot de passe");
        }
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Annuaire : réponse HTTP " + response.statusCode());
        }
        accounts.typed = account;
        return Map.of("message", "Compte de dépôt accepté par l'annuaire (gardé pour cette session seulement)",
                "etat", state());
    }

    /**
     * Où en est la mise en route : organisation créée, annuaire joignable et installé avec la bonne clé, compte,
     * clé de fraîcheur déléguée et publiée. Chaque étape est vérifiée à l'instant.
     */
    private Map<String, Object> startup() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("etat", uncheckedState());
        Map<String, Object> directory = new LinkedHashMap<>();
        try {
            HttpResponse<String> response = calls.get("/directory/v1/organization", false);
            directory.put("joignable", response.statusCode() == 200);
            if (response.statusCode() == 200) {
                JsonNode o = Json.MAPPER.readTree(response.body());
                directory.put("organisation", o.path("organization").asString(""));
                directory.put("empreinte", o.path("shortCode").asString(""));
                directory.put("memeCle", initialized() && session.publicKey().key().shortCode().equals(o.path("shortCode")
                        .asString("")));
                directory.put("fraicheurPubliee", calls.get("/directory/v1/freshness", false).statusCode() == 200);
            } else {
                directory.put("detail", "réponse HTTP " + response.statusCode());
            }
        } catch (IOException | RuntimeException e) {
            directory.put("joignable", false);
            directory.put("detail", e.getMessage());
        }
        r.put("annuaire", directory);
        Map<String, Object> freshness = new LinkedHashMap<>();
        freshness.put("cle", freshnessKey().toString());
        freshness.put("delegation", delegationFile().toString());
        if (Files.exists(delegationFile())) {
            try {
                FreshnessDelegation d = Json.read(SignedDocument.fromJson(Files.readString(
                        delegationFile())).payload(), FreshnessDelegation.class, "Délégation de fraîcheur");
                freshness.put("numero", d.serial());
                freshness.put("jusquAu", d.validUntil().toString());
                freshness.put("expireBientot", d.validUntil().isBefore(clock.instant().plus(Duration.ofDays(7))));
            } catch (IOException | RuntimeException e) {
                freshness.put("erreur", "Délégation illisible : " + e.getMessage());
            }
        }
        r.put("fraicheur", freshness);
        return r;
    }

    private Map<String, Object> uncheckedState() {
        try {
            return state();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Délègue (ou renouvelle) la clé de fraîcheur, équivalent de {@code fraicheur-deleguer}. */
    private Map<String, Object> delegateFreshness(JsonNode body) throws IOException {
        long validity = body.path("jours").asLong(30);
        if (validity < 1 || validity > 90) {
            throw new Refusal(422, "Validité de la délégation : de 1 à 90 jours");
        }
        long serial = 1;
        if (Files.exists(delegationFile())) {
            serial = Json.read(SignedDocument.fromJson(Files.readString(delegationFile())).payload(),
                    FreshnessDelegation.class, "Délégation de fraîcheur").serial() + 1;
        }
        Organization organization = session.signer(body);
        HybridKeyPair key = HybridKeyPair.generate();
        SignedDocument delegation = organization.delegateFreshness(key.publicKey(), clock.instant(),
                Duration.ofDays(validity), serial);
        Files.deleteIfExists(freshnessKey());
        KeyFiles.writePrivate(freshnessKey(), key, null);
        KeyFiles.replace(delegationFile(), delegation.toJson());
        String message = "Clé de fraîcheur n° " + serial + " déléguée pour " + validity + " jours : "
                + freshnessKey().getFileName() + " et " + delegationFile().getFileName() + " sont à installer sur le "
                + "service d'annuaire";
        out.println(message + " (" + freshnessKey().getParent() + ")");
        return session.answer(message);
    }
}
