package com.imagunity.directory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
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

    /** Entrées actives qui expirent dans ce délai : proposées au renouvellement. */
    static final Duration RENEW_BEFORE = Duration.ofDays(15);
    /** Durée sans usage après laquelle la clé gardée en mémoire est oubliée. */
    static final Duration KEEP = Duration.ofMinutes(15);
    static final int MAX_BODY = 16 * 1024;
    private static final Map<String, String> FILES = Map.of(
            "/", "index.html",
            "/interface.js", "interface.js",
            "/interface.css", "interface.css");

    private final Path keys;
    private final Path codesFile;
    private final DirectoryCalls calls;
    private final Optional<ConfigurationTrial> trial = ConfigurationTrial.available();
    private final long days;
    private final Clock clock;
    private final PrintStream out;
    private final char[] environmentPassphrase;
    private final Accounts accounts;
    /** Clé publique de l'organisation ; {@code null} tant qu'elle n'est pas créée (onglet « Démarrage »). */
    private volatile KeyFiles.OrganizationPublicKey publicKey;
    private final HttpServer server;
    private final String token;
    private final CountDownLatch closed = new CountDownLatch(1);
    private Organization kept;
    private Instant keptUntil = Instant.MIN;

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
        this.environmentPassphrase = environmentPassphrase;
        this.accounts = accounts;
        Path publicFile = publicFile(keys);
        if (java.nio.file.Files.exists(keys) != java.nio.file.Files.exists(publicFile)) {
            throw new DirectoryException("Clé de l'organisation incomplète : " + (java.nio.file.Files.exists(keys)
                    ? publicFile : keys) + " manquant (restaurer la sauvegarde des deux fichiers)");
        }
        this.publicKey = java.nio.file.Files.exists(publicFile) ? KeyFiles.readOrganizationPublic(publicFile) : null;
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
        return publicKey != null;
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
        forget();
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
                } catch (tools.jackson.core.JacksonException e) {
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
    private static final java.util.Set<String> BEFORE_CREATION = java.util.Set.of("GET /api/etat",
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
                    java.nio.file.Files.readString(publicFile(keys)));
            case "POST /api/fraicheur" -> delegateFreshness(body);
            case "POST /api/sauvegarde" -> backup();
            case "GET /api/configurations" -> configurations();
            case "POST /api/configuration" -> publishConfiguration(body);
            case "POST /api/configuration/essai" -> tryConfiguration(body);
            case "POST /api/essai-connexion" -> requestTest(body);
            case "GET /api/demandes" -> pending();
            case "POST /api/valider" -> validate(body);
            case "POST /api/refuser" -> refuse(body);
            case "GET /api/box" -> boxes();
            case "POST /api/renouveler" -> renew(body);
            case "POST /api/revoquer" -> revoke(body);
            case "GET /api/codes" -> codes();
            case "POST /api/codes" -> createCode(body);
            case "POST /api/codes/retirer" -> removeCode(body);
            case "GET /api/partenaires" -> partners();
            case "POST /api/partenaires/cle" -> partnerKey(body);
            case "POST /api/partenaires" -> recognize(body);
            case "POST /api/partenaires/renouveler" -> renewRecognition(body);
            case "POST /api/partenaires/revoquer" -> revokeRecognition(body);
            case "POST /api/oublier" -> {
                forget();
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
        state.put("organisation", publicKey.organization());
        state.put("empreinteOrganisation", publicKey.key().shortCode());
        state.put("annuaire", calls.directory());
        state.put("validiteJours", days);
        state.put("renouvelerAvantJours", RENEW_BEFORE.toDays());
        state.put("phrase", phraseState());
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
        return java.util.stream.Stream.of(keys, publicFile(keys), codesFile).map(Path::toAbsolutePath)
                .filter(java.nio.file.Files::isRegularFile).toList();
    }

    private static String sha256(Path file) throws IOException {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.nio.file.Files.readAllBytes(file)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Date de la dernière sauvegarde, et fichiers modifiés ou créés depuis. */
    private Map<String, Object> backupState() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        Map<String, String> recorded = Map.of();
        Path record = backupRecord();
        if (java.nio.file.Files.isRegularFile(record)) {
            try {
                JsonNode r = Json.MAPPER.readTree(java.nio.file.Files.readString(record));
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
            if (!sha256(file).equals(recorded.get(name))) {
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
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        Map<String, String> hashes = new LinkedHashMap<>();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (Path file : backupFiles()) {
                String name = file.getFileName().toString();
                if (hashes.containsKey(name)) {
                    continue;
                }
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(name);
                entry.setLastModifiedTime(java.nio.file.Files.getLastModifiedTime(file));
                zip.putNextEntry(entry);
                zip.write(java.nio.file.Files.readAllBytes(file));
                zip.closeEntry();
                hashes.put(name, sha256(file));
            }
            zip.putNextEntry(new java.util.zip.ZipEntry("LISEZMOI.txt"));
            zip.write(("Sauvegarde du dossier de l'organisation « " + publicKey.organization() + " » ("
                    + publicKey.key().shortCode() + "), le " + now + ".\n\n"
                    + "organisation.json est la clé privée, chiffrée par la phrase de passe : rangez cette archive sur "
                    + "un support séparé (clé USB au coffre), et la phrase de passe ailleurs.\n"
                    + "Pour restaurer : recopier ces fichiers dans le dossier de l'outil du responsable.\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("le", now.toString());
        record.put("fichiers", hashes);
        java.nio.file.Files.writeString(backupRecord(), Json.MAPPER.writeValueAsString(record));
        String day = now.atZone(java.time.ZoneOffset.UTC).toLocalDate().toString();
        out.println("Sauvegarde du dossier de l'organisation remise au navigateur (" + String.join(", ",
                hashes.keySet()) + ")");
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("nom", "imagunity-sauvegarde-" + publicKey.organization() + "-" + day + ".zip");
        answer.put("contenu", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        answer.put("sauvegarde", backupState());
        return answer;
    }

    // --- Configuration des box : nœuds et routes DICOM, signés ici et publiés ---

    /** Document de configuration publié, vérifié avec la clé de l'organisation. */
    private record PublishedConfiguration(CentralConfiguration configuration, SignedDocument document) {
    }

    /** Documents de configuration publiés, vérifiés (un document daté du futur ou d'une autre clé est ignoré). */
    private List<PublishedConfiguration> publishedConfigurations() throws IOException {
        HttpResponse<String> response = calls.read("/directory/v1/configurations");
        if (response.statusCode() == 404) {
            return List.of();
        }
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Lecture des configurations refusée par l'annuaire (HTTP " + response.statusCode()
                    + ")");
        }
        List<PublishedConfiguration> list = new ArrayList<>();
        for (JsonNode item : Json.MAPPER.readTree(response.body()).path("configurations")) {
            try {
                SignedDocument document = SignedDocument.fromJson(item.toString());
                list.add(new PublishedConfiguration(CentralConfiguration.verify(document, publicKey.organization(),
                        publicKey.key(), clock), document));
            } catch (DirectoryException | IllegalArgumentException e) {
                // signé par une autre clé, ou altéré : ignoré
            }
        }
        return list;
    }

    /** Document en vigueur pour une box : celui de numéro le plus haut qui la vise (comme la box le choisit). */
    private static Optional<CentralConfiguration> effective(List<PublishedConfiguration> all, BoxEntry entry) {
        return all.stream().map(PublishedConfiguration::configuration)
                .filter(c -> c.target().includes(entry.boxId(), entry.groups()))
                .max(java.util.Comparator.comparingLong(CentralConfiguration::sequence));
    }

    /** Version appliquée et dernier refus de chaque box, d'après leurs comptes rendus (compte du responsable). */
    private Map<String, JsonNode> reports() {
        Map<String, JsonNode> reports = new LinkedHashMap<>();
        try {
            HttpResponse<String> response = calls.get("/admin/api/state", true);
            if (response.statusCode() == 200) {
                for (JsonNode box : Json.MAPPER.readTree(response.body()).path("boxes")) {
                    reports.put(box.path("boxId").asString(""), box);
                }
            }
        } catch (IOException | RuntimeException e) {
            // comptes rendus facultatifs : l'onglet s'affiche sans eux
        }
        return reports;
    }

    /**
     * Pour chaque box active : document en vigueur (nœuds, routes, règles), version qu'elle applique ; et les box
     * qu'une route peut désigner (celles de l'organisation, et celles des partenaires reconnus).
     */
    private Map<String, Object> configurations() throws IOException {
        Instant now = clock.instant();
        List<PublishedConfiguration> all = publishedConfigurations();
        Map<String, JsonNode> reports = reports();
        List<Map<String, Object>> boxes = new ArrayList<>();
        List<Map<String, Object>> targets = new ArrayList<>();
        for (Published p : published().values()) {
            BoxEntry e = p.entry();
            if (e.statusAt(now) != BoxEntry.Status.ACTIVE) {
                continue;
            }
            targets.add(Map.of("boxId", e.boxId().toString(), "nom", e.displayName(), "organisation",
                    publicKey.organization()));
            Map<String, Object> box = new LinkedHashMap<>();
            box.put("boxId", e.boxId().toString());
            box.put("nom", e.displayName());
            box.put("groupes", e.groups());
            Optional<CentralConfiguration> c = effective(all, e);
            box.put("numero", c.map(CentralConfiguration::sequence).orElse(0L));
            box.put("cible", c.map(x -> x.target().all() ? "toute l'organisation" : x.target().boxes()
                    .contains(e.boxId()) ? "cette box" : "groupes " + String.join(", ", x.target().groups()))
                    .orElse(null));
            box.put("dicom", c.map(CentralConfiguration::dicom).orElse(null));
            box.put("priorite", c.map(x -> x.priority() != null).orElse(false));
            box.put("routage", c.map(x -> x.routing() != null).orElse(false));
            JsonNode r = reports.get(e.boxId().toString());
            if (r != null) {
                box.put("appliquee", r.path("applied").isNumber() ? r.get("applied").asLong() : null);
                box.put("refusee", r.path("refused").isNumber() ? r.get("refused").asLong() : null);
                box.put("refus", r.path("refusal").isString() ? r.get("refusal").asString() : null);
            }
            if (c.map(CentralConfiguration::dicom).isPresent()) {
                box.put("appareils", devices(e));
            }
            boxes.add(box);
        }
        for (PublishedRecognition pr : recognitions()) {
            Recognition rec = pr.recognition();
            if (rec.statusAt(now) != BoxEntry.Status.ACTIVE) {
                continue;
            }
            try {
                HttpResponse<String> response = calls.read("/directory/v1/partners/" + rec.partner().fingerprint()
                        + "/entries");
                if (response.statusCode() != 200) {
                    continue;
                }
                EntryVerifier verifier = new EntryVerifier(rec.partner().organization(), rec.partner().publicKey(),
                        SerialMemory.inMemory(), clock);
                for (JsonNode item : Json.MAPPER.readTree(response.body()).path("entries")) {
                    try {
                        BoxEntry e = verifier.verify(SignedDocument.fromJson(item.toString())).entry();
                        if (e.statusAt(now) == BoxEntry.Status.ACTIVE) {
                            targets.add(Map.of("boxId", e.boxId().toString(), "nom", e.displayName(), "organisation",
                                    rec.partner().organization()));
                        }
                    } catch (DirectoryException | IllegalArgumentException ignored) {
                        // entrée altérée : non proposée
                    }
                }
            } catch (IOException | RuntimeException e) {
                // annuaire du partenaire illisible : ses box ne sont pas proposées
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("box", boxes);
        result.put("destinations", targets);
        result.put("prochainNumero", all.stream().mapToLong(c -> c.configuration().sequence()).max().orElse(0) + 1);
        return result;
    }

    /**
     * Essai de la configuration en cours d'édition sur un examen fictif : route qu'une instance suivrait, avec le code
     * de routage de la box. Rien n'est signé ni publié.
     */
    private Map<String, Object> tryConfiguration(JsonNode body) {
        ConfigurationTrial trial = this.trial.orElseThrow(() -> new Refusal(501,
                "Essai indisponible dans cette installation de l'outil"));
        CentralConfiguration.Dicom dicom;
        try {
            dicom = Json.MAPPER.treeToValue(body.path("dicom"), CentralConfiguration.Dicom.class);
        } catch (RuntimeException e) {
            throw new Refusal(422, "Configuration DICOM illisible : " + e.getMessage());
        }
        if (dicom == null) {
            throw new Refusal(422, "Configuration DICOM absente");
        }
        String from = body.path("de").asString("").strip();
        try {
            Map<String, String> fields = fields(body.path("champs").asString(""));
            ConfigurationTrial.Result result;
            if (body.path("sens").asString("").equals("reception")) {
                result = trial.incoming(dicom, from.isEmpty() ? null : UUID.fromString(from), fields);
            } else {
                result = trial.outgoing(dicom, from, body.path("aetAppele").asString(""), fields);
            }
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("route", result.route());
            answer.put("rang", result.rank());
            answer.put("vers", result.to());
            return answer;
        } catch (IllegalArgumentException e) {
            throw new Refusal(422, e.getMessage());
        }
    }

    /**
     * « Tester maintenant » : demande signée à la box d'essayer tout de suite la connexion de chacune de ses
     * destinations, déposée dans l'annuaire, qui réveille la box ; elle répond par son compte rendu.
     */
    private Map<String, Object> requestTest(JsonNode body) throws IOException {
        UUID boxId = boxId(body);
        Published p = published().get(boxId);
        if (p == null || p.entry().statusAt(clock.instant()) != BoxEntry.Status.ACTIVE) {
            throw new Refusal(404, "Box " + boxId + " absente de l'annuaire ou inactive");
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        SignedDocument request = organization.signTestRequest(boxId, clock.instant());
        HttpResponse<String> response = calls.post("/directory/v1/test-requests", request);
        if (response.statusCode() == 404) {
            throw new Refusal(502, "L'annuaire ne connaît pas les demandes d'essai : mettez-le à jour. La box essaie "
                    + "de toute façon ses destinations toutes les 30 minutes.");
        }
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            throw new Refusal(502, "Demande d'essai refusée par l'annuaire (HTTP " + response.statusCode() + ")");
        }
        TestRequest sent = Json.read(request.payload(), TestRequest.class, "Demande d'essai");
        String message = "Essai de connexion demandé à « " + p.entry().displayName() + " » : elle répond dans "
                + "quelques secondes (au plus à sa prochaine lecture de l'annuaire)";
        out.println(message);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("id", sent.id());
        answer.put("le", sent.requestedAt().toString());
        answer.put("message", message);
        answer.put("phrase", phraseState());
        return answer;
    }

    /** Champs d'un examen fictif : {@code Modality=CT; SeriesDescription=THORAX}. */
    static Map<String, String> fields(String text) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : text.split(";")) {
            if (part.isBlank()) {
                continue;
            }
            int equals = part.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("Champ « " + part.strip() + " » : écrire Mot-clé=valeur, par "
                        + "exemple Modality=CT");
            }
            fields.put(part.substring(0, equals).strip(), part.substring(equals + 1).strip());
        }
        return fields;
    }

    /**
     * Ce que la box constate de ses appareils (essais de connexion, envois reçus), d'après son dernier compte rendu
     * signé par elle ; vide sans compte rendu lisible.
     */
    private Map<String, Object> devices(BoxEntry entry) {
        Map<String, Object> devices = new LinkedHashMap<>();
        try {
            calls.report(entry).ifPresent(report -> {
                Map<String, NodeCheck> nodes = new LinkedHashMap<>();
                report.nodes().forEach(check -> nodes.put(check.node(), check));
                devices.put("le", report.reportedAt().toString());
                devices.put("noeuds", nodes);
                devices.put("essai", report.answered());
            });
        } catch (IOException | RuntimeException ex) {
            // compte rendu facultatif : les appareils s'affichent sans leur état
        }
        return devices;
    }

    /**
     * Signe et publie la configuration DICOM d'une box : un document qui la vise elle seule, de numéro suivant, qui
     * garde les règles de priorité du document en vigueur pour elle (l'ancien bloc de routage n'est pas repris : les
     * box ne l'appliquent plus).
     */
    private Map<String, Object> publishConfiguration(JsonNode body) throws IOException {
        UUID boxId = boxId(body);
        Published p = published().get(boxId);
        if (p == null || p.entry().statusAt(clock.instant()) != BoxEntry.Status.ACTIVE) {
            throw new Refusal(404, "Box " + boxId + " absente de l'annuaire ou inactive");
        }
        CentralConfiguration.Dicom dicom;
        try {
            dicom = Json.MAPPER.treeToValue(body.path("dicom"), CentralConfiguration.Dicom.class);
        } catch (RuntimeException e) {
            throw new Refusal(422, "Configuration DICOM illisible : " + e.getMessage());
        }
        if (dicom == null) {
            throw new Refusal(422, "Configuration DICOM absente");
        }
        List<PublishedConfiguration> all = publishedConfigurations();
        Optional<CentralConfiguration> current = effective(all, p.entry());
        long sequence = all.stream().mapToLong(c -> c.configuration().sequence()).max().orElse(0) + 1;
        String comment = body.path("motif").asString("").strip();
        CentralConfiguration draft = CentralConfiguration.draft(publicKey.organization(),
                CentralConfiguration.Target.of(List.of(boxId)), sequence, clock.instant(), "responsable",
                comment.isEmpty() ? null : comment, current.map(CentralConfiguration::priority).orElse(null),
                null, dicom);
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        HttpResponse<String> response = calls.post("/directory/v1/configurations", organization
                .signConfiguration(draft));
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            String detail = response.body();
            try {
                detail = Json.MAPPER.readTree(response.body()).path("detail").asString(detail);
            } catch (RuntimeException ignored) {
                // corps non JSON : tel quel
            }
            throw new Refusal(response.statusCode() == 422 ? 422 : 502, "Publication refusée par l'annuaire : "
                    + detail);
        }
        String message = "Configuration n° " + sequence + " de « " + p.entry().displayName() + " » signée et "
                + "publiée : la box l'applique à sa prochaine lecture de l'annuaire";
        out.println(message);
        return Map.of("message", message, "phrase", phraseState());
    }

    // --- Démarrage : création de l'organisation, vérifications, clé de fraîcheur ---

    /** Crée la clé de l'organisation (équivalent de {@code organisation-creer}), si elle n'existe pas encore. */
    private synchronized Map<String, Object> createOrganization(JsonNode body) throws IOException {
        if (initialized() || java.nio.file.Files.exists(keys)) {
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
                java.nio.file.Files.createDirectories(dir);
            }
            KeyFiles.writePrivate(keys, pair, first);
            KeyFiles.writeOrganizationPublic(publicFile(keys), id, pair.publicKey());
            publicKey = KeyFiles.readOrganizationPublic(publicFile(keys));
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
                directory.put("memeCle", initialized() && publicKey.key().shortCode().equals(o.path("shortCode")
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
        if (java.nio.file.Files.exists(delegationFile())) {
            try {
                FreshnessDelegation d = Json.read(SignedDocument.fromJson(java.nio.file.Files.readString(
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
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Délègue (ou renouvelle) la clé de fraîcheur, équivalent de {@code fraicheur-deleguer}. */
    private Map<String, Object> delegateFreshness(JsonNode body) throws IOException {
        long validity = body.path("jours").asLong(30);
        if (validity < 1 || validity > 90) {
            throw new Refusal(422, "Validité de la délégation : de 1 à 90 jours");
        }
        long serial = 1;
        if (java.nio.file.Files.exists(delegationFile())) {
            serial = Json.read(SignedDocument.fromJson(java.nio.file.Files.readString(delegationFile())).payload(),
                    FreshnessDelegation.class, "Délégation de fraîcheur").serial() + 1;
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        HybridKeyPair key = HybridKeyPair.generate();
        SignedDocument delegation = organization.delegateFreshness(key.publicKey(), clock.instant(),
                Duration.ofDays(validity), serial);
        java.nio.file.Files.deleteIfExists(freshnessKey());
        KeyFiles.writePrivate(freshnessKey(), key, null);
        KeyFiles.replace(delegationFile(), delegation.toJson());
        String message = "Clé de fraîcheur n° " + serial + " déléguée pour " + validity + " jours : "
                + freshnessKey().getFileName() + " et " + delegationFile().getFileName() + " sont à installer sur le "
                + "service d'annuaire";
        out.println(message + " (" + freshnessKey().getParent() + ")");
        return Map.of("message", message, "phrase", phraseState());
    }

    /** {@code inutile} (clé en clair), {@code environnement}, {@code gardee} ou {@code requise}. */
    private String phraseState() throws IOException {
        if (!KeyFiles.isProtected(keys)) {
            return "inutile";
        }
        if (environmentPassphrase != null) {
            return "environnement";
        }
        return keptKey().isPresent() ? "gardee" : "requise";
    }

    /** Entrées publiées des box, vérifiées avec la clé de l'organisation (réutilisation d'un code). */
    private Optional<BoxEntry> publishedEntry(UUID boxId) throws IOException {
        return calls.publishedEntry(boxId, publicKey.organization(), publicKey.key());
    }

    private List<Map<String, Object>> pending() throws IOException {
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        PendingRequest.PublishedEntries published = this::publishedEntry;
        List<Map<String, Object>> list = new ArrayList<>();
        for (JsonNode item : listed()) {
            Optional<PendingRequest> assessed = PendingRequest.assess(item, codes, clock.instant(), published);
            if (assessed.isEmpty()) {
                continue;
            }
            PendingRequest p = assessed.get();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("boxId", p.boxId().toString());
            d.put("statut", p.status().label);
            d.put("detail", p.detail());
            d.put("recueLe", item.path("receivedAt").isMissingNode() ? null : item.get("receivedAt").asString());
            if (p.request() != null) {
                d.put("nomPropose", p.request().displayName());
                d.put("empreinte", p.fingerprint());
            }
            if (p.code() != null && p.status() == PendingRequest.Status.CODE_VERIFIE) {
                d.put("nom", p.code().name());
                d.put("groupes", p.code().groups());
            }
            list.add(d);
        }
        return list;
    }

    private JsonNode listed() throws IOException {
        HttpResponse<String> response = calls.get("/directory/v1/enrollment-requests", true);
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Lecture des demandes refusée par l'annuaire (HTTP " + response.statusCode()
                    + ")" + (response.statusCode() == 401 ? " : compte du responsable incorrect" : ""));
        }
        return Json.MAPPER.readTree(response.body());
    }

    /** Demande en attente de cette box, réexaminée à l'instant : rien n'est repris de la page. */
    private PendingRequest current(JsonNode body) throws IOException {
        UUID boxId = boxId(body);
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        PendingRequest.PublishedEntries published = this::publishedEntry;
        for (JsonNode item : listed()) {
            Optional<PendingRequest> p = PendingRequest.assess(item, codes, clock.instant(), published);
            if (p.isPresent() && p.get().boxId().equals(boxId)) {
                return p.get();
            }
        }
        throw new Refusal(404, "Plus de demande en attente pour la box " + boxId + " : déjà traitée ?");
    }

    private static UUID boxId(JsonNode body) {
        try {
            return UUID.fromString(body.path("boxId").asString());
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "Identifiant de box manquant ou mal formé");
        }
    }

    private Map<String, Object> validate(JsonNode body) throws IOException {
        PendingRequest p = current(body);
        if (!p.signable()) {
            throw new Refusal(409, "Validation impossible : " + p.detail());
        }
        if (!p.fingerprint().equals(body.path("empreinte").asString())) {
            throw new Refusal(409, "La demande de cette box a changé depuis l'affichage : actualiser et comparer "
                    + "à nouveau l'empreinte");
        }
        String name;
        List<String> groups;
        if (p.status() == PendingRequest.Status.CODE_VERIFIE) {
            name = p.code().name();
            groups = p.code().groups();
        } else {
            if (!body.path("empreinteVerifiee").asBoolean(false)) {
                throw new Refusal(422, "Demande sans code : comparer d'abord l'empreinte avec l'installateur");
            }
            String chosen = body.path("nom").asString("").strip();
            name = chosen.isEmpty() ? p.request().displayName() : chosen;
            if (name.length() > 256) {
                throw new Refusal(422, "Nom de box trop long (256 caractères au plus)");
            }
            List<String> asked = new ArrayList<>();
            body.path("groupes").forEach(g -> asked.add(g.asString().strip()));
            groups = BoxEntry.groups(asked.stream().filter(g -> !g.isEmpty()).toList());
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        long serial = calls.nextSerial(p.boxId());
        SignedDocument entry = organization.enroll(p.submission().request(), clock.instant(), Duration.ofDays(days),
                serial, groups, name);
        HttpResponse<String> published = calls.post("/directory/v1/entries", entry);
        if (published.statusCode() != 201 && published.statusCode() != 200) {
            throw new Refusal(502, "Publication refusée par l'annuaire (HTTP " + published.statusCode() + ") : "
                    + published.body());
        }
        if (p.code() != null) {
            EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
            codes.replace(p.code(), p.code().used(p.boxId(), p.keyFingerprint(), clock.instant())).write(codesFile);
        }
        String message = "Box « " + name + " » enrôlée et publiée (n° " + serial + ", " + days + " jours"
                + (groups.isEmpty() ? "" : ", groupes " + String.join(", ", groups)) + ")";
        out.println(message + " : " + p.boxId());
        return Map.of("message", message, "phrase", phraseState());
    }

    private Map<String, Object> refuse(JsonNode body) throws IOException {
        UUID boxId = boxId(body);
        HttpResponse<String> response = calls.delete("/directory/v1/enrollment-requests/" + boxId);
        if (response.statusCode() == 404) {
            throw new Refusal(404, "Plus de demande en attente pour la box " + boxId + " : déjà traitée ?");
        }
        if (response.statusCode() != 204 && response.statusCode() != 200) {
            throw new Refusal(502, "Refus non enregistré par l'annuaire (HTTP " + response.statusCode() + ")");
        }
        out.println("Demande de la box " + boxId + " refusée");
        return Map.of("message", "Demande refusée : les nouveaux envois de cette box seront ignorés 30 jours");
    }

    // --- Box de l'organisation : renouvellement, révocation ---

    /** Entrée publiée d'une box, vérifiée avec la clé de l'organisation. */
    private record Published(SignedDocument document, BoxEntry entry) {
    }

    /** Entrées publiées dans l'annuaire et signées par cette organisation (les autres sont ignorées). */
    private Map<UUID, Published> published() throws IOException {
        HttpResponse<String> response = calls.read("/directory/v1/entries");
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Lecture de l'annuaire refusée (HTTP " + response.statusCode() + ")");
        }
        EntryVerifier verifier = new EntryVerifier(publicKey.organization(), publicKey.key(),
                SerialMemory.inMemory(), clock);
        Map<UUID, Published> all = new LinkedHashMap<>();
        for (JsonNode item : Json.MAPPER.readTree(response.body()).path("entries")) {
            try {
                SignedDocument document = SignedDocument.fromJson(item.toString());
                BoxEntry entry = verifier.verify(document).entry();
                all.put(entry.boxId(), new Published(document, entry));
            } catch (DirectoryException | IllegalArgumentException e) {
                // entrée d'un autre responsable, ou altérée : ni montrée ni réémise
            }
        }
        return all;
    }

    private List<Map<String, Object>> boxes() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Published p : published().values()) {
            BoxEntry e = p.entry();
            BoxEntry.Status status = e.statusAt(now);
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("boxId", e.boxId().toString());
            b.put("nom", e.displayName());
            b.put("groupes", e.groups());
            b.put("statut", status.name());
            b.put("serie", e.serial());
            b.put("valideDu", e.validFrom().toString());
            b.put("valideJusquau", e.validUntil().toString());
            b.put("empreinte", HybridPublicKey.decode(e.signingKeys()).shortCode());
            if (e.revoked()) {
                b.put("revoqueeLe", e.revokedAt().toString());
                b.put("motif", e.revocationReason());
            }
            b.put("aRenouveler", status == BoxEntry.Status.EXPIRED || status == BoxEntry.Status.ACTIVE
                    && e.validUntil().isBefore(now.plus(RENEW_BEFORE)));
            list.add(b);
        }
        list.sort(java.util.Comparator.comparing(b -> ((String) b.get("nom")).toLowerCase(java.util.Locale.ROOT)));
        return list;
    }

    private static List<UUID> boxIds(JsonNode body) {
        List<UUID> ids = new ArrayList<>();
        try {
            body.path("boxIds").forEach(id -> ids.add(UUID.fromString(id.asString())));
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "Identifiant de box mal formé");
        }
        if (ids.isEmpty() || ids.size() > 500) {
            throw new Refusal(400, "Choisir de 1 à 500 box à renouveler");
        }
        return ids;
    }

    /** Renouvelle les entrées choisies (mêmes clés, adresses et groupes), relues dans l'annuaire à l'instant. */
    private Map<String, Object> renew(JsonNode body) throws IOException {
        List<UUID> ids = boxIds(body);
        Map<UUID, Published> all = published();
        for (UUID id : ids) {
            Published p = all.get(id);
            if (p == null) {
                throw new Refusal(404, "Box " + id + " absente de l'annuaire");
            }
            if (p.entry().revoked()) {
                throw new Refusal(409, "Box « " + p.entry().displayName() + " » révoquée : pas de renouvellement");
            }
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        List<String> done = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (UUID id : ids) {
            Published p = all.get(id);
            HttpResponse<String> response = calls.post("/directory/v1/entries",
                    organization.renew(p.document(), clock.instant(), Duration.ofDays(days),
                            calls.reportedProtocols(p.entry())));
            if (response.statusCode() == 201 || response.statusCode() == 200) {
                done.add(p.entry().displayName());
            } else {
                failed.add(p.entry().displayName() + " (HTTP " + response.statusCode() + " : " + response.body()
                        + ")");
            }
        }
        String message = done.size() + " entrée(s) renouvelée(s) pour " + days + " jours"
                + (failed.isEmpty() ? "" : " ; refusée(s) par l'annuaire : " + String.join(", ", failed));
        out.println(message);
        if (done.isEmpty()) {
            throw new Refusal(502, message);
        }
        return Map.of("message", message, "phrase", phraseState());
    }

    /** Révoque une box : entrée de numéro suivant, marquée révoquée, avec le motif. */
    private Map<String, Object> revoke(JsonNode body) throws IOException {
        UUID boxId = boxId(body);
        String reason = body.path("motif").asString("").strip();
        if (reason.isEmpty() || reason.length() > 500) {
            throw new Refusal(422, "Motif de révocation obligatoire (500 caractères au plus)");
        }
        Published p = published().get(boxId);
        if (p == null) {
            throw new Refusal(404, "Box " + boxId + " absente de l'annuaire");
        }
        if (p.entry().revoked()) {
            throw new Refusal(409, "Box « " + p.entry().displayName() + " » déjà révoquée");
        }
        if (!p.entry().displayName().equals(body.path("confirmation").asString(""))) {
            throw new Refusal(422, "Recopier exactement le nom de la box pour confirmer la révocation");
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        HttpResponse<String> response = calls.post("/directory/v1/entries",
                organization.revoke(p.document(), clock.instant(), reason));
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            throw new Refusal(502, "Révocation refusée par l'annuaire (HTTP " + response.statusCode() + ") : "
                    + response.body());
        }
        String message = "Box « " + p.entry().displayName() + " » révoquée : les autres box cessent d'échanger avec "
                + "elle à leur prochaine lecture de l'annuaire";
        out.println(message + " (" + boxId + ", motif : " + reason + ")");
        return Map.of("message", message, "phrase", phraseState());
    }

    // --- Codes d'enrôlement ---

    private List<Map<String, Object>> codes() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (EnrollmentCodes.Entry c : EnrollmentCodes.read(codesFile).codes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", EnrollmentCode.id(c.code()));
            m.put("nom", c.name());
            m.put("groupes", c.groups());
            m.put("creeLe", c.createdAt().toString());
            m.put("expireLe", c.expiresAt().toString());
            if (c.usedAt() != null) {
                m.put("statut", "utilise");
                m.put("utiliseLe", c.usedAt().toString());
                m.put("boxId", c.boxId().toString());
            } else if (!now.isBefore(c.expiresAt())) {
                m.put("statut", "expire");
            } else {
                m.put("statut", "libre");
                m.put("code", c.code());
            }
            list.add(m);
        }
        java.util.Collections.reverse(list);
        return list;
    }

    private Map<String, Object> createCode(JsonNode body) throws IOException {
        List<String> groups = new ArrayList<>();
        body.path("groupes").forEach(g -> groups.add(g.asString().strip()));
        EnrollmentCodes.Entry entry = EnrollmentCodes.create(body.path("nom").asString(""),
                groups.stream().filter(g -> !g.isEmpty()).toList(), body.path("validiteJours").asLong(30),
                clock.instant());
        EnrollmentCodes.read(codesFile).with(entry).write(codesFile);
        out.println("Code d'enrôlement tiré pour la box « " + entry.name() + " », valable jusqu'au "
                + entry.expiresAt().atZone(java.time.ZoneOffset.UTC).toLocalDate());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", "Code tiré pour la box « " + entry.name() + " » : à transmettre hors bande à l'installateur");
        m.put("code", entry.code());
        m.put("nom", entry.name());
        m.put("groupes", entry.groups());
        m.put("expireLe", entry.expiresAt().toString());
        m.put("ligne", "IMAGUNITY_DIRECTORY_ENROLLMENT_CODE=" + entry.code());
        return m;
    }

    /** Retire un code pas encore utilisé : une box qui le présenterait n'est plus reconnue. */
    private Map<String, Object> removeCode(JsonNode body) throws IOException {
        String id = body.path("id").asString("");
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        EnrollmentCodes.Entry entry = codes.byId(id).orElseThrow(() -> new Refusal(404, "Code inconnu"));
        if (entry.usedAt() != null) {
            throw new Refusal(409, "Code déjà utilisé par la box " + entry.boxId() + " : gardé pour mémoire");
        }
        codes.without(entry).write(codesFile);
        out.println("Code d'enrôlement de la box « " + entry.name() + " » retiré");
        return Map.of("message", "Code de la box « " + entry.name() + " » retiré");
    }

    // --- Organisations partenaires (fédération) ---

    /** Reconnaissance publiée, vérifiée avec la clé publique de l'organisation. */
    private record PublishedRecognition(Recognition recognition, SignedDocument document) {
    }

    private List<PublishedRecognition> recognitions() throws IOException {
        HttpResponse<String> response = calls.read("/directory/v1/recognitions");
        if (response.statusCode() == 404) {
            return List.of();
        }
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Lecture des reconnaissances refusée par l'annuaire (HTTP " + response.statusCode()
                    + ")");
        }
        List<PublishedRecognition> list = new ArrayList<>();
        for (JsonNode item : Json.MAPPER.readTree(response.body()).path("recognitions")) {
            try {
                SignedDocument document = SignedDocument.fromJson(item.toString());
                list.add(new PublishedRecognition(new RecognitionVerifier(publicKey.organization(), publicKey.key(),
                        SerialMemory.inMemory()).verify(document), document));
            } catch (DirectoryException | IllegalArgumentException e) {
                // publiée par une autre clé, ou altérée : ni montrée ni réémise
            }
        }
        return list;
    }

    private PublishedRecognition recognition(JsonNode body) throws IOException {
        String fingerprint = body.path("empreinte").asString("");
        return recognitions().stream().filter(r -> r.recognition().partner().fingerprint().equals(fingerprint))
                .findFirst().orElseThrow(() -> new Refusal(404, "Organisation partenaire inconnue"));
    }

    private List<Map<String, Object>> partners() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (PublishedRecognition p : recognitions()) {
            Recognition r = p.recognition();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("organisation", r.partner().organization());
            m.put("empreinte", r.partner().fingerprint());
            m.put("empreinteCourte", r.partner().shortCode());
            m.put("statut", r.statusAt(now).name());
            m.put("serie", r.serial());
            m.put("valideJusquau", r.validUntil().toString());
            m.put("annuaire", r.partner().directory());
            m.put("relais", r.partner().relays());
            m.put("groupesLocaux", r.scope().localGroups());
            m.put("groupesPartenaire", r.scope().partnerGroups());
            if (r.revoked()) {
                m.put("revoqueeLe", r.revokedAt().toString());
                m.put("motif", r.revocationReason());
            }
            list.add(m);
        }
        list.sort(java.util.Comparator.comparing(m -> (String) m.get("organisation")));
        return list;
    }

    private static KeyFiles.OrganizationPublicKey pastedKey(JsonNode body) {
        String text = body.path("cle").asString("");
        if (text.isBlank()) {
            throw new Refusal(422, "Coller le contenu du fichier de clé publique du partenaire (.pub.json)");
        }
        try {
            return KeyFiles.parseOrganizationPublic(text);
        } catch (DirectoryException | IllegalArgumentException e) {
            throw new Refusal(422, "Clé publique du partenaire illisible : " + e.getMessage());
        }
    }

    /** Organisation et empreinte de la clé collée, à comparer hors bande avant de signer. */
    private Map<String, Object> partnerKey(JsonNode body) {
        KeyFiles.OrganizationPublicKey key = pastedKey(body);
        if (key.key().fingerprint().equals(publicKey.key().fingerprint())) {
            throw new Refusal(422, "C'est la clé de cette organisation");
        }
        return Map.of("organisation", key.organization(), "empreinteCourte", key.key().shortCode(),
                "empreinte", key.key().fingerprint());
    }

    private static List<String> list(JsonNode node) {
        List<String> values = new ArrayList<>();
        node.forEach(v -> values.add(v.asString().strip()));
        return values.stream().filter(v -> !v.isEmpty()).toList();
    }

    /** Reconnaît une organisation (ou réémet sa reconnaissance), après confirmation de son empreinte. */
    private Map<String, Object> recognize(JsonNode body) throws IOException {
        KeyFiles.OrganizationPublicKey key = pastedKey(body);
        if (!key.key().fingerprint().equals(body.path("empreinte").asString(""))) {
            throw new Refusal(409, "La clé collée a changé depuis l'affichage de son empreinte");
        }
        if (!body.path("empreinteVerifiee").asBoolean(false)) {
            throw new Refusal(422, "Comparer d'abord l'empreinte avec le responsable partenaire, hors bande");
        }
        Recognition.Partner partner;
        Recognition.Scope scope;
        try {
            partner = new Recognition.Partner(key.organization(), key.signingKeys(), body.path("annuaire")
                    .asString(""), list(body.path("relais")));
            scope = new Recognition.Scope(list(body.path("groupesLocaux")), list(body.path("groupesPartenaire")));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new Refusal(422, e.getMessage());
        }
        Optional<PublishedRecognition> current = recognitions().stream()
                .filter(r -> r.recognition().partner().fingerprint().equals(partner.fingerprint())).findFirst();
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        SignedDocument document = current.isEmpty()
                ? organization.recognize(partner, scope, clock.instant(), Duration.ofDays(days))
                : organization.renewRecognition(current.get().document(), partner, scope, clock.instant(),
                Duration.ofDays(days));
        publishRecognition(document);
        String message = "Organisation « " + partner.organization() + " » reconnue (" + days + " jours)"
                + (scope.empty() ? " ; périmètre vide : aucun échange tant que des groupes ne sont pas désignés" : "")
                + ". L'échange ne marchera qu'une fois cette organisation reconnue à son tour par le partenaire";
        out.println(message);
        return Map.of("message", message, "phrase", phraseState());
    }

    private Map<String, Object> renewRecognition(JsonNode body) throws IOException {
        PublishedRecognition p = recognition(body);
        Recognition r = p.recognition();
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        publishRecognition(organization.renewRecognition(p.document(), r.partner(), r.scope(), clock.instant(),
                Duration.ofDays(days)));
        String message = "Reconnaissance de « " + r.partner().organization() + " » renouvelée pour " + days + " jours";
        out.println(message);
        return Map.of("message", message, "phrase", phraseState());
    }

    private Map<String, Object> revokeRecognition(JsonNode body) throws IOException {
        PublishedRecognition p = recognition(body);
        Recognition r = p.recognition();
        String reason = body.path("motif").asString("").strip();
        if (reason.isEmpty() || reason.length() > 500) {
            throw new Refusal(422, "Motif de révocation obligatoire (500 caractères au plus)");
        }
        if (r.revoked()) {
            throw new Refusal(409, "Reconnaissance déjà révoquée");
        }
        if (!r.partner().organization().equals(body.path("confirmation").asString(""))) {
            throw new Refusal(422, "Recopier exactement le nom de l'organisation pour confirmer la révocation");
        }
        Organization organization = organization(body.path("phrase").asString(""), body.path("garder")
                .asBoolean(false));
        publishRecognition(organization.revokeRecognition(p.document(), clock.instant(), reason));
        String message = "Reconnaissance de « " + r.partner().organization() + " » révoquée : les échanges avec ses "
                + "box cessent à la prochaine lecture de l'annuaire";
        out.println(message);
        return Map.of("message", message, "phrase", phraseState());
    }

    private void publishRecognition(SignedDocument document) throws IOException {
        HttpResponse<String> response = calls.post("/directory/v1/recognitions", document);
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            throw new Refusal(502, "Publication refusée par l'annuaire (HTTP " + response.statusCode() + ") : "
                    + response.body());
        }
    }

    // --- Clé de l'organisation ---

    private Optional<Organization> keptKey() {
        if (kept != null && clock.instant().isBefore(keptUntil)) {
            return Optional.of(kept);
        }
        kept = null;
        return Optional.empty();
    }

    private void forget() {
        kept = null;
        keptUntil = Instant.MIN;
    }

    /** Clé de l'organisation : gardée, ou déchiffrée avec la phrase saisie (ou celle de l'environnement). */
    private Organization organization(String typed, boolean keep) throws IOException {
        Optional<Organization> already = keptKey();
        if (already.isPresent()) {
            keptUntil = clock.instant().plus(KEEP);
            return already.get();
        }
        HybridKeyPair pair;
        if (!KeyFiles.isProtected(keys)) {
            pair = KeyFiles.readPrivate(keys);
        } else {
            char[] passphrase = !typed.isEmpty() ? typed.toCharArray()
                    : environmentPassphrase == null ? null : environmentPassphrase.clone();
            if (passphrase == null) {
                throw new Refusal(422, "Phrase de passe de la clé du responsable requise");
            }
            try {
                pair = KeyFiles.readPrivate(keys, passphrase);
            } catch (DirectoryException e) {
                throw new Refusal(403, e.getMessage());
            } finally {
                Arrays.fill(passphrase, '\0');
            }
        }
        if (!pair.publicKey().fingerprint().equals(publicKey.key().fingerprint())) {
            throw new Refusal(422, "La clé privée ne correspond pas à la clé publique de l'organisation");
        }
        Organization organization = new Organization(publicKey.organization(), pair);
        if (keep) {
            kept = organization;
            keptUntil = clock.instant().plus(KEEP);
        }
        return organization;
    }
}
