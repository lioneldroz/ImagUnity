package com.imagunity.rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.dcm4che3.data.Attributes;

/**
 * Condition sur les champs DICOM d'une instance, commune aux règles de priorité et aux filtres des routes. Vérifiée
 * et préparée une fois, puis évaluée pour chaque instance.
 *
 * <ul>
 *   <li>{@code and} : tous les champs doivent correspondre ; {@code or} : un seul suffit ; les deux ensemble : tous
 *       ceux de {@code and} et au moins un de {@code or}. Sans champ : toujours vraie.</li>
 *   <li>Un champ est un mot-clé du dictionnaire DICOM ({@code Modality}, {@code SeriesDescription}…), sans tenir
 *       compte de la casse.</li>
 *   <li>Motif : valeur exacte ({@code CT}), {@code *} pour n'importe quelle suite de caractères ({@code CHU*} :
 *       commence par ; {@code *THORAX*} : contient), {@code ?} pour un caractère ; {@code |} sépare des valeurs
 *       possibles ({@code *THORAX*|*POUMON*}) ; un {@code !} initial inverse le tout ({@code !SR|KO}). La casse et les
 *       espaces autour de la valeur sont ignorés.</li>
 *   <li>Un champ à plusieurs valeurs ({@code ImageType}) correspond si l'une d'elles correspond ; un champ absent
 *       vaut la chaîne vide ({@code ""} : absent ; {@code "!"} : présent).</li>
 * </ul>
 */
public final class DicomCondition {

    /** Toujours vraie. */
    public static final DicomCondition ALWAYS = new DicomCondition(List.of(), List.of());

    /** Champ d'une condition : le mot-clé et le motif tels qu'écrits, l'étiquette et le motif préparés. */
    private record Field(String keyword, String pattern, int tag, FieldPattern compiled) {

        boolean matches(Attributes dataset) {
            return compiled.matches(dataset.getStrings(tag));
        }

        @Override
        public String toString() {
            return keyword + "=" + pattern;
        }
    }

    private final List<Field> and;
    private final List<Field> or;

    private DicomCondition(List<Field> and, List<Field> or) {
        this.and = and;
        this.or = or;
    }

    /**
     * Condition vérifiée : mots-clés connus, motifs présents.
     *
     * @param context début des messages d'erreur, par exemple « Route sortante scanner »
     * @param and     champs qui doivent tous correspondre : mot-clé → motif, ou {@code null}
     * @param or      champs dont un seul suffit, ou {@code null}
     * @throws IllegalArgumentException si un mot-clé est inconnu ou un motif absent
     */
    public static DicomCondition of(String context, Map<String, String> and, Map<String, String> or) {
        return new DicomCondition(fields(context, and), fields(context, or));
    }

    private static List<Field> fields(String context, Map<String, String> fields) {
        return fields == null ? List.of() : fields.entrySet().stream().map(e -> field(context, e.getKey(),
                e.getValue())).toList();
    }

    private static Field field(String context, String keyword, String pattern) {
        int tag = DicomKeywords.tagOf(keyword, context);
        if (pattern == null) {
            throw new IllegalArgumentException(context + " : motif absent pour " + keyword);
        }
        return new Field(keyword, pattern, tag, new FieldPattern(pattern));
    }

    /**
     * Refuse une condition admise mais qui ne ferait pas ce que son auteur attend : un champ inutilisable
     * ({@link DicomKeywords#requireUsable}), ou un {@code !} ailleurs qu'en tête d'un motif, où il serait pris comme
     * du texte. À contrôler avant une publication seulement : une box continue d'appliquer un document déjà publié.
     *
     * @throws IllegalArgumentException au premier champ concerné
     */
    public void requireEffective(String context) {
        Stream.concat(and.stream(), or.stream()).forEach(field -> {
            DicomKeywords.requireUsable(field.tag(), field.keyword(), context);
            if (field.compiled().hasMisplacedNegation()) {
                throw new IllegalArgumentException(context + " : motif « " + field.pattern() + " » pour "
                        + field.keyword() + " : « ! » s'écrit une seule fois, en tête, et inverse tout le motif ; "
                        + "« !MR|CT » : ni MR ni CT");
            }
        });
    }

    /** Vrai si l'instance remplit la condition. */
    public boolean matches(Attributes dataset) {
        return and.stream().allMatch(f -> f.matches(dataset))
                && (or.isEmpty() || or.stream().anyMatch(f -> f.matches(dataset)));
    }

    /** Vrai si la condition n'a aucun champ : toute instance la remplit. */
    public boolean isAlways() {
        return and.isEmpty() && or.isEmpty();
    }

    /** Champs qui doivent tous correspondre : mot-clé → motif, tels qu'écrits. */
    public Map<String, String> and() {
        return written(and);
    }

    /** Champs dont un seul suffit : mot-clé → motif, tels qu'écrits. */
    public Map<String, String> or() {
        return written(or);
    }

    private static Map<String, String> written(List<Field> fields) {
        Map<String, String> written = new LinkedHashMap<>();
        fields.forEach(f -> written.put(f.keyword(), f.pattern()));
        return written;
    }

    /**
     * Résumé lisible, sans valeur de patient : {@code Modality=CT, InstitutionName=CHU*}, puis
     * {@code ou (ImageType=*LOCALIZER* | SeriesDescription=*SCOUT*)} ; {@code toujours} sans champ.
     */
    public String describe() {
        List<String> parts = new ArrayList<>();
        and.forEach(f -> parts.add(f.toString()));
        if (!or.isEmpty()) {
            parts.add("ou (" + or.stream().map(Field::toString).collect(Collectors.joining(" | ")) + ")");
        }
        return parts.isEmpty() ? "toujours" : String.join(", ", parts);
    }
}
