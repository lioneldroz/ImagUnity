package com.imagunity.rules;

import java.util.Arrays;
import java.util.List;

/**
 * Motif sur les valeurs d'un champ, préparé une fois : valeurs possibles séparées par {@code |}, chacune avec ses
 * jokers ({@link Wildcard}) ; un {@code !} en tête inverse le tout.
 */
final class FieldPattern {

    private final boolean negated;
    private final List<String> alternatives;
    private final List<Wildcard> wildcards;

    FieldPattern(String pattern) {
        String clean = pattern.strip(); // « !SR|KO » précédé d'espaces : inversion, pas « !SR »
        negated = clean.startsWith("!");
        alternatives = Arrays.stream((negated ? clean.substring(1) : clean).split("\\|", -1)).map(String::strip)
                .toList();
        wildcards = alternatives.stream().map(Wildcard::new).toList();
    }

    /** Vrai si l'une des valeurs du champ correspond ; un champ absent ({@code null}) vaut la chaîne vide. */
    boolean matches(String[] values) {
        boolean any = values == null || values.length == 0 ? matches("")
                : Arrays.stream(values).anyMatch(this::matches);
        return negated != any;
    }

    private boolean matches(String value) {
        String clean = value == null ? "" : value.strip();
        return wildcards.stream().anyMatch(w -> w.matches(clean));
    }

    /** Vrai si un {@code !} commence une valeur possible, où il est pris comme du texte. */
    boolean hasMisplacedNegation() {
        return alternatives.stream().anyMatch(a -> a.startsWith("!"));
    }
}
