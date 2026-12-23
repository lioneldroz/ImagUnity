package com.imagunity.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Motifs à jokers : mêmes réponses que l'expression régulière équivalente. */
class WildcardTest {

    /** Expression régulière équivalente, employée ici comme référence. */
    private static boolean expected(String pattern, String value) {
        StringBuilder regex = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            regex.append(c == '*' ? ".*" : c == '?' ? "." : Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL)
                .matcher(value).matches();
    }

    private static String random(Random random, String alphabet, int maxLength) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(maxLength + 1); i > 0; i--) {
            text.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return text.toString();
    }

    @Test
    void sameAnswersAsTheRegularExpression() {
        Random random = new Random(42);
        int matching = 0;
        for (int i = 0; i < 50_000; i++) {
            String pattern = random(random, "abAÉ.**?", 7);
            String value = random(random, "aBé.\n", 8);
            boolean expected = expected(pattern, value);
            assertThat(new Wildcard(pattern).matches(value)).as("« %s » sur « %s »", pattern, value)
                    .isEqualTo(expected);
            matching += expected ? 1 : 0;
        }
        assertThat(matching).as("les deux réponses sont essayées").isBetween(5_000, 45_000);
    }

    @Test
    void emptyPatternsAndValues() {
        assertThat(new Wildcard("").matches("")).isTrue();
        assertThat(new Wildcard("").matches("a")).isFalse();
        assertThat(new Wildcard("**").matches("")).isTrue();
        assertThat(new Wildcard("?").matches("")).isFalse();
        assertThat(new Wildcard("  ct ").matches("CT")).as("espaces autour du motif").isTrue();
    }
}
