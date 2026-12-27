package com.imagunity.release;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Options d'une commande de {@link ReleaseTool}. */
final class Options {

    private static final Set<String> FLAGS = Set.of("sans-phrase", "essai", "complet");
    /** Options de chaque commande. */
    private static final Map<String, Set<String>> COMMANDS = Map.ofEntries(
            Map.entry("cle-creer", Set.of("editeur", "cles", "sans-phrase")),
            Map.entry("empreinte", Set.of("cle-publique")),
            Map.entry("signer", Set.of("cles", "artefact", "registre", "sortie", "version", "sequence", "produit")),
            Map.entry("verifier", Set.of("cle-publique", "manifeste", "artefact", "produit")),
            Map.entry("choisir", Set.of("essai")),
            Map.entry("telecharger", Set.of()),
            Map.entry("mettre-a-jour", Set.of()),
            Map.entry("surveiller", Set.of()),
            Map.entry("interroger", Set.of("complet")),
            Map.entry("confirmer", Set.of("numero")),
            Map.entry("ecarter", Set.of("numero")),
            Map.entry("preparer-base", Set.of("numero", "confirmee")));

    private final Map<String, String> values;

    private Options(Map<String, String> values) {
        this.values = values;
    }

    /**
     * Lit la commande, puis ses options.
     *
     * @throws UsageException si la commande ou une option est inconnue, ou mal écrite
     */
    static Options parse(String[] args) {
        if (args.length == 0) {
            throw new UsageException("Commande manquante");
        }
        Set<String> known = COMMANDS.get(args[0]);
        if (known == null) {
            throw new UsageException("Commande inconnue : " + args[0]);
        }
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new UsageException("Argument inattendu : " + args[i]);
            }
            String name = args[i].substring(2);
            if (!known.contains(name)) {
                throw new UsageException("Option inconnue pour " + args[0] + " : --" + name);
            }
            if (FLAGS.contains(name)) {
                options.put(name, "");
            } else if (i + 1 < args.length) {
                options.put(name, args[++i]);
            } else {
                throw new UsageException("Valeur manquante pour --" + name);
            }
        }
        return new Options(options);
    }

    boolean has(String name) {
        return values.containsKey(name);
    }

    String get(String name, String byDefault) {
        return values.getOrDefault(name, byDefault);
    }

    /** Valeur d'une option obligatoire. */
    String require(String name) {
        String value = values.get(name);
        if (value == null) {
            throw new UsageException("Option manquante : --" + name);
        }
        return value;
    }

    /** Numéro de version obligatoire. */
    long requireNumber(String name) {
        try {
            return Long.parseLong(require(name));
        } catch (NumberFormatException e) {
            throw new UsageException("Numéro attendu pour --" + name + " : " + get(name, ""));
        }
    }

    /** Commande mal écrite, ou à laquelle il manque une option : l'usage est rappelé. */
    static final class UsageException extends RuntimeException {

        UsageException(String message) {
            super(message);
        }
    }
}
