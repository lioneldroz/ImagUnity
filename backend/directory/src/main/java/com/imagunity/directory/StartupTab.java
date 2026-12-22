package com.imagunity.directory;

import com.imagunity.directory.LocalInterface.Refusal;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Onglet « Démarrage » : création de l'organisation, compte de dépôt, clé de fraîcheur ; et état de l'interface. */
final class StartupTab {

    private final InterfaceSession session;
    private final Path keys;
    private final DirectoryCalls calls;
    private final LocalInterface.Accounts accounts;
    private final BackupTab backup;
    private final long days;
    private final Clock clock;
    private final PrintStream out;

    StartupTab(InterfaceSession session, Path keys, DirectoryCalls calls, LocalInterface.Accounts accounts, BackupTab backup, long days, Clock clock, PrintStream out) {
        this.session = session;
        this.keys = keys;
        this.calls = calls;
        this.accounts = accounts;
        this.backup = backup;
        this.days = days;
        this.clock = clock;
        this.out = out;
    }

    /** Fichiers de la clé de fraîcheur déléguée, rangés à côté de la clé de l'organisation. */
    private Path freshnessKey() {
        return keys.toAbsolutePath().resolveSibling("fraicheur.json");
    }

    private Path delegationFile() {
        return keys.toAbsolutePath().resolveSibling("delegation.json");
    }

    Map<String, Object> state() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("initialisee", session.initialized());
        state.put("annuaire", calls.directory());
        state.put("compte", accounts.state());
        state.put("fichierCle", keys.toAbsolutePath().toString());
        state.put("dossier", keys.toAbsolutePath().getParent().toString());
        if (!session.initialized()) {
            return state;
        }
        state.put("organisation", session.publicKey().organization());
        state.put("empreinteOrganisation", session.publicKey().key().shortCode());
        state.put("annuaire", calls.directory());
        state.put("validiteJours", days);
        state.put("renouvelerAvantJours", BoxTab.RENEW_BEFORE.toDays());
        state.put("phrase", session.phraseState());
        state.put("sauvegarde", backup.state());
        return state;
    }

    /** Crée la clé de l'organisation (équivalent de {@code organisation-creer}), si elle n'existe pas encore. */
    synchronized Map<String, Object> createOrganization(JsonNode body) throws IOException {
        if (session.initialized() || Files.exists(keys)) {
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
            KeyFiles.writeOrganizationPublic(LocalInterface.publicFile(keys), id, pair.publicKey());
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
    Map<String, Object> typeAccount(JsonNode body) throws IOException {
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
        accounts.type(account);
        return Map.of("message", "Compte de dépôt accepté par l'annuaire (gardé pour cette session seulement)",
                "etat", state());
    }

    /**
     * Où en est la mise en route : organisation créée, annuaire joignable et installé avec la bonne clé, compte,
     * clé de fraîcheur déléguée et publiée. Chaque étape est vérifiée à l'instant.
     */
    Map<String, Object> startup() {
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
                directory.put("memeCle", session.initialized() && session.publicKey().key().shortCode().equals(o.path("shortCode")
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
    Map<String, Object> delegateFreshness(JsonNode body) throws IOException {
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
