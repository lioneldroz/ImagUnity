package com.imagunity.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Anciens réglages locaux de la box, remplacés par l'annuaire et la configuration centrale. Ceux qui protégeaient moins
 * la box l'empêchent de démarrer ; les autres sont ignorés, et signalés au démarrage pour qu'on les retire.
 */
public final class FormerSettings {

    /** Ancien réglage qui permettait des paquets en clair, le temps de migrer un parc. */
    public static final String ENCRYPTION_REQUIRED = "imagunity.directory.encryption-required";

    private FormerSettings() {
    }

    /** Refuse le démarrage d'une box encore réglée pour accepter les paquets en clair. */
    public static void refuseClearPackets(Environment environment) {
        String required = environment.getProperty(ENCRYPTION_REQUIRED);
        if (required != null && !Boolean.parseBoolean(required.strip())) {
            throw new IllegalStateException("IMAGUNITY_DIRECTORY_ENCRYPTION_REQUIRED=" + required + " n'est plus "
                    + "possible : le chiffrement applicatif des paquets est obligatoire. Retirer ce réglage, et faire "
                    + "réémettre l'entrée d'annuaire des box qui ne publient pas de clés de chiffrement");
        }
    }

    /** Anciens interrupteurs : annuaire facultatif, configuration locale seulement (verrouillage local). */
    static final Map<String, String> REMOVED_SWITCHES = Map.of(
            "imagunity.directory.enabled", "IMAGUNITY_DIRECTORY_ENABLED",
            "imagunity.central-configuration.enabled", "IMAGUNITY_CENTRAL_CONFIGURATION");

    /**
     * Refuse le démarrage d'une box encore réglée pour se passer de l'annuaire ou de la configuration centrale,
     * plutôt que d'ignorer ce réglage en silence : sa configuration vient désormais toujours du responsable.
     */
    public static void refuseRemovedSwitches(Environment environment) {
        REMOVED_SWITCHES.forEach((property, variable) -> {
            // IMAGUNITY_CENTRAL_CONFIGURATION ne correspond pas au nom de sa propriété : Spring ne fait pas le lien.
            String value = environment.getProperty(property, environment.getProperty(variable));
            if (value != null && !Boolean.parseBoolean(value.strip())) {
                throw new IllegalStateException(variable + "=" + value + " n'est plus possible : l'annuaire et la "
                        + "configuration centrale sont obligatoires. Retirer ce réglage");
            }
        });
    }

    /** Ancienne route locale, lue seulement pour la signaler. */
    record FormerRoute(String calledAet) {
    }

    /** Ancienne règle de routage locale, lue seulement pour la signaler. */
    record FormerRule(String name) {
    }

    /**
     * Anciens réglages locaux encore présents (émetteurs, routes, routage par champ) : ils sont ignorés, la
     * configuration centrale décidant seule. Signalés au démarrage pour qu'on les retire. Lus comme Spring les lisait,
     * y compris en variables d'environnement indexées ({@code IMAGUNITY_DICOM_ROUTES_0_CALLED_AET}).
     */
    public static List<String> dicomInput(Environment environment) {
        Binder binder = Binder.get(environment);
        List<String> found = new ArrayList<>();
        if (binder.bind("imagunity.dicom.allowed-calling-aets", Bindable.setOf(String.class))
                .map(aets -> aets.stream().anyMatch(a -> a != null && !a.isBlank())).orElse(false)) {
            found.add("imagunity.dicom.allowed-calling-aets");
        }
        if (filled(binder, "imagunity.dicom.routes", FormerRoute.class)) {
            found.add("imagunity.dicom.routes");
        }
        if (binder.bind("imagunity.dicom.routing-aet", String.class).map(aet -> !aet.isBlank()).orElse(false)) {
            found.add("imagunity.dicom.routing-aet");
        }
        if (filled(binder, "imagunity.dicom.rules", FormerRule.class)) {
            found.add("imagunity.dicom.rules");
        }
        return found;
    }

    /** Ancienne règle de priorité locale, lue seulement pour la signaler. */
    record FormerPriorityRule(String name) {
    }

    /**
     * Anciens réglages locaux de priorité encore présents (règles, fichier, priorité par défaut) : ignorés, signalés au
     * démarrage pour qu'on les retire. Lus comme Spring les lisait, y compris en variables d'environnement indexées
     * ({@code IMAGUNITY_PRIORITY_RULES_0_NAME}).
     */
    public static List<String> priority(Environment environment) {
        Binder binder = Binder.get(environment);
        // IMAGUNITY_PRIORITY_DEFAULT était repris sous ce nom exact par la configuration par défaut ;
        // IMAGUNITY_PRIORITY_FILE se lit aussi sous le nom imagunity.priority.file.
        List<String> found = new ArrayList<>(present(environment, List.of("IMAGUNITY_PRIORITY_DEFAULT",
                "imagunity.priority.default-priority", "imagunity.priority.file")));
        if (filled(binder, "imagunity.priority.rules", FormerPriorityRule.class)) {
            found.add("imagunity.priority.rules");
        }
        return found;
    }

    /** Anciens réglages locaux de la restitution (PACS et AET de la box), remplacés par la configuration centrale. */
    private static final List<String> RESTORE = List.of("IMAGUNITY_PACS_HOST",
            "IMAGUNITY_PACS_PORT", "IMAGUNITY_PACS_AET", "IMAGUNITY_BOX_AET", "imagunity.restore.pacs-host",
            "imagunity.restore.pacs-port", "imagunity.restore.pacs-aet", "imagunity.restore.box-aet");

    /** Anciens réglages de restitution encore présents : ignorés, signalés au démarrage pour qu'on les retire. */
    public static List<String> restore(Environment environment) {
        return present(environment, RESTORE);
    }

    /** Réglages de la liste présents et non vides. */
    private static List<String> present(Environment environment, List<String> keys) {
        return keys.stream().filter(key -> {
            String value = environment.getProperty(key);
            return value != null && !value.isBlank();
        }).toList();
    }

    /** Vrai si l'ancienne liste {@code key} a au moins un élément. */
    private static boolean filled(Binder binder, String key, Class<?> item) {
        return binder.bind(key, Bindable.listOf(item)).map(list -> !list.isEmpty()).orElse(false);
    }
}
