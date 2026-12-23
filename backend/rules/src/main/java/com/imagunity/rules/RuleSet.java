package com.imagunity.rules;

import com.imagunity.domain.exam.SeriesPriority;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.VR;

/**
 * Règles de priorité d'un document de configuration centralisée : vérifiées et compilées une fois, puis appliquées par
 * la box ou essayées par l'interface d'administration.
 *
 * @param priority règles de priorité, ou {@code null} si le document n'en porte pas
 */
public record RuleSet(PriorityRules priority) {

    /** Description d'une règle de priorité. */
    public record Spec(String name, Integer priority, Map<String, String> and, Map<String, String> or) {
    }

    /**
     * Vérifie et compile des règles.
     *
     * @param defaultPriority priorité par défaut, ou {@code null} : 5
     * @param priority        règles de priorité, ou {@code null} si le document n'en porte pas
     * @throws IllegalArgumentException à la première règle invalide (mot-clé inconnu, motif absent…), avec un message
     *                                  explicite
     */
    public static RuleSet compile(Integer defaultPriority, List<Spec> priority) {
        if (priority == null) {
            return new RuleSet(null);
        }
        List<PriorityRule> rules = new ArrayList<>();
        for (Spec spec : priority) {
            if (spec.priority() == null) {
                throw new IllegalArgumentException("Règle de priorité " + spec.name() + " sans priorité");
            }
            rules.add(new PriorityRule(spec.name(), spec.priority(), new DicomCondition(spec.and(), spec.or())));
        }
        return new RuleSet(new PriorityRules(defaultPriority == null ? SeriesPriority.DEFAULT : defaultPriority,
                rules));
    }

    /**
     * Résultat d'un essai sur un en-tête.
     *
     * @param priority     priorité de la série, ou 0 sans règles de priorité
     * @param priorityRule règle de priorité appliquée, ou {@code null} (priorité par défaut)
     */
    public record Trial(int priority, String priorityRule) {
    }

    /** Essaie les règles sur un en-tête DICOM (données synthétiques). */
    public Trial trial(Attributes dataset) {
        return priority == null ? new Trial(0, null) : new Trial(priority.priorityOf(dataset),
                priority.ruleFor(dataset).map(PriorityRule::name).orElse(null));
    }

    /**
     * En-tête DICOM d'essai à partir de mots-clés : {@code Modality=CT} ; plusieurs valeurs séparées par {@code \}.
     *
     * @throws IllegalArgumentException si un mot-clé est inconnu, ou désigne un champ inutilisable,
     *                                  ou si une valeur n'est pas du type du champ (un nombre pour {@code Rows})
     */
    public static Attributes dataset(Map<String, String> fields) {
        Attributes dataset = new Attributes();
        fields.forEach((keyword, value) -> {
            int tag = DicomCondition.tagOf(keyword, "En-tête d'essai");
            DicomCondition.requireUsable(tag, keyword, "En-tête d'essai");
            VR vr = ElementDictionary.vrOf(tag, null);
            if (value == null || value.isEmpty()) {
                dataset.setNull(tag, vr);
                return;
            }
            try {
                dataset.setString(tag, vr, value.split("\\\\", -1));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("En-tête d'essai : valeur « " + value + " » invalide pour "
                        + keyword, e);
            }
        });
        return dataset;
    }
}
