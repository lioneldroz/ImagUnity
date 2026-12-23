package com.imagunity.rules;

/**
 * Motif à jokers : {@code *} pour n'importe quelle suite de caractères, {@code ?} pour un seul. La casse et les espaces
 * autour du motif sont ignorés.
 *
 * <p>Pas d'expression régulière : avec plusieurs {@code *}, elle essaie toutes les répartitions possibles, et une
 * longue valeur fabriquée exprès par un émetteur l'occuperait très longtemps. Ici, seul le dernier {@code *} rencontré est
 * reconsidéré : le temps ne dépasse pas la longueur de la valeur multipliée par celle du motif.
 */
final class Wildcard {

    private final int[] pattern;

    Wildcard(String pattern) {
        this.pattern = folded(pattern.strip());
    }

    /** Vrai si toute la valeur correspond au motif. */
    boolean matches(String value) {
        int[] text = folded(value);
        int t = 0;
        int p = 0;
        int star = -1; // dernier « * » rencontré
        int resume = 0; // fin de ce qu'il couvre
        while (t < text.length) {
            if (p < pattern.length && pattern[p] == '*') {
                star = p++;
                resume = t;
            } else if (p < pattern.length && (pattern[p] == '?' || pattern[p] == text[t])) {
                p++;
                t++;
            } else if (star >= 0) {
                p = star + 1; // le « * » couvre un caractère de plus
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length && pattern[p] == '*') {
            p++;
        }
        return p == pattern.length;
    }

    /** Caractères sans distinction de casse, comme {@link String#equalsIgnoreCase}. */
    private static int[] folded(String text) {
        return text.codePoints().map(c -> Character.toLowerCase(Character.toUpperCase(c))).toArray();
    }
}
