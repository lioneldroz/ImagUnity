package com.imagunity.directory.admin;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Organization;
import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Ce que partagent les commandes de {@link AdminTool} : options, clés, confirmation, appels à l'annuaire. */
abstract class AdminCommand {

    /** Option, compte ou phrase de passe manquants : à corriger sur la ligne de commande. */
    static final class MissingOptionException extends RuntimeException {
        MissingOptionException(String message) {
            super(message);
        }
    }

    /** D'où une commande est lancée : sorties, horloge, variables d'environnement et saisie au terminal. */
    record Terminal(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment,
                    AdminTool.Prompt prompt) {
    }

    final PrintStream out;
    final PrintStream err;
    final Clock clock;
    final Map<String, String> options;
    private final Map<String, String> environment;
    private final AdminTool.Prompt prompt;

    AdminCommand(Terminal terminal, Map<String, String> options) {
        this.out = terminal.out();
        this.err = terminal.err();
        this.clock = terminal.clock();
        this.environment = terminal.environment();
        this.prompt = terminal.prompt();
        this.options = options;
    }

    String require(String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new MissingOptionException("Option manquante : --" + name);
        }
        return value;
    }

    /** Durée en jours donnée par {@code --validite-jours}. */
    long validityDays(String byDefault) {
        return Long.parseLong(options.getOrDefault("validite-jours", byDefault));
    }

    /** Compte de dépôt donné, s'il y en a un, sans le vérifier. */
    String givenAccount() {
        return options.getOrDefault("compte", environment.get(AdminTool.ACCOUNT_VARIABLE));
    }

    /** Annuaire publié, vérifié avec la clé publique de l'organisation. */
    PublishedDirectory published() throws IOException {
        OrganizationPublicKey own = OrganizationPublicKey.read(Path.of(require("cles") + ".pub.json"));
        return new PublishedDirectory(calls(), own.organization(), own.key(), clock);
    }

    /** Reconnaissances courantes publiées sur l'annuaire ; celles qui ne se vérifient pas sont signalées. */
    List<Published<Recognition>> recognitions() throws IOException {
        return published().recognitions(reason -> err.println("Reconnaissance écartée : " + reason));
    }

    boolean confirmed(String question) {
        if (options.containsKey("confirmer")) {
            return true;
        }
        String answer = prompt.answer(question);
        return answer != null && answer.strip().equalsIgnoreCase("oui");
    }

    /** Valeurs de cette option, séparées par des virgules ; aucune si elle est absente. */
    List<String> listOption(String name) {
        return options.containsKey(name) ? Arrays.stream(options.get(name).split(",")).map(String::strip)
                .filter(v -> !v.isEmpty()).toList() : List.of();
    }

    static String day(Instant instant) {
        return instant.atZone(ZoneOffset.UTC).toLocalDate().toString();
    }

    DirectoryCalls calls() {
        return new DirectoryCalls(require("annuaire"), this::account);
    }

    /** Lecture sur le service d'annuaire ; avec le compte du responsable si {@code account}. */
    HttpResponse<String> get(String path, boolean account) throws IOException {
        return calls().get(path, account);
    }

    String account() {
        String account = givenAccount();
        if (account == null || !account.contains(":")) {
            throw new MissingOptionException("Compte de dépôt manquant : --compte utilisateur:mot-de-passe ou "
                    + AdminTool.ACCOUNT_VARIABLE);
        }
        return account;
    }

    /** Dépôt d'un document signé sur le service d'annuaire, avec le compte du responsable. */
    HttpResponse<String> post(String path, SignedDocument document) throws IOException {
        DirectoryCalls calls = calls();
        account();
        return calls.post(path, document);
    }

    Organization organization() throws IOException {
        Path keys = Path.of(require("cles"));
        OrganizationPublicKey publicKey = OrganizationPublicKey.read(Path.of(keys + ".pub.json"));
        HybridKeyPair pair = readKeys(keys, AdminTool.ORGANIZATION_PASSPHRASE,
                "Phrase de passe de la clé du responsable");
        return Organization.of(publicKey, pair);
    }

    void warnClear(Path file) {
        err.println("Attention : clé non protégée par phrase de passe (" + file + ") ; la protéger avec « proteger »");
    }

    /** Lit une clé privée ; demande sa phrase de passe si elle est protégée, avertit sinon. */
    HybridKeyPair readKeys(Path file, String variable, String label) throws IOException {
        if (!KeyFiles.isProtected(file)) {
            warnClear(file);
            return KeyFiles.readPrivate(file);
        }
        char[] passphrase = passphrase(variable, label, false);
        if (passphrase == null) {
            throw new MissingOptionException("Clé protégée : phrase de passe dans " + variable
                    + " ou saisie au terminal");
        }
        return KeyFiles.readPrivate(file, passphrase);
    }

    /** Phrase de passe donnée par cette variable d'environnement ; {@code null} si aucune. */
    char[] givenPassphrase(String variable) {
        String given = environment.get(variable);
        return given == null || given.isEmpty() ? null : given.toCharArray();
    }

    /** Phrase de passe : variable d'environnement, sinon terminal (confirmée si {@code confirm}). */
    char[] passphrase(String variable, String label, boolean confirm) {
        char[] given = givenPassphrase(variable);
        if (given != null) {
            return given;
        }
        char[] first = prompt.ask(label);
        if (first == null || !confirm) {
            return first;
        }
        char[] second = prompt.ask(label + " (confirmation)");
        if (second == null || !Arrays.equals(first, second)) {
            throw new IllegalArgumentException("Les deux saisies de la phrase de passe diffèrent");
        }
        return first;
    }

    static SignedDocument read(Path file) throws IOException {
        return SignedDocument.fromJson(Files.readString(file, StandardCharsets.UTF_8));
    }

    static void write(Path file, SignedDocument document) throws IOException {
        Files.writeString(file, document.toJson(), StandardCharsets.UTF_8);
    }

    /** Annonce le résultat d'un dépôt : nouveau, déjà publié à l'identique, ou refusé ; rend le code de sortie. */
    int report(HttpResponse<String> response, String created, String already) {
        switch (response.statusCode()) {
            case 201 -> out.println(created);
            case 200 -> out.println(already);
            default -> {
                return refused("Publication", response);
            }
        }
        return 0;
    }

    /** Annonce le refus de l'annuaire ; rend le code de sortie. */
    int refused(String what, HttpResponse<String> response) {
        err.println(what + " refusée (HTTP " + response.statusCode() + ") : " + response.body());
        return 1;
    }
}
