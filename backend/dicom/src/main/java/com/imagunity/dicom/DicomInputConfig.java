package com.imagunity.dicom;

import com.imagunity.rules.RoutingRule;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.util.StringUtils;

/**
 * Configuration de l'entrée DICOM de la box. Les valeurs absentes ou vides sont normalisées ({@code null} pour
 * l'adresse d'écoute et la destination de routage, collections vides sinon), et les espaces autour des AET sont
 * retirés : les utilisateurs de la configuration n'ont pas à s'en soucier.
 *
 * @param bindAddress        adresse d'écoute ({@code null} : toutes les interfaces du réseau local)
 * @param port               port DICOM (11112 par convention)
 * @param allowedCallingAets AET des émetteurs locaux autorisés (PACS, stations). Liste vide : tout est refusé.
 * @param routes             destination DICOM (AET appelé) → partenaire destinataire, dans l'ordre de la
 *                           configuration. Envoyer à une destination, c'est désigner le destinataire.
 * @param storageDir         dossier de réception des instances
 * @param studyIdleTimeout   délai sans nouvelle instance au-delà duquel une étude est considérée complète
 * @param minFreeSpace       espace disque minimal à conserver, en octets ; en dessous, les instances sont refusées
 * @param routingAet         destination DICOM dont le partenaire est choisi par les règles ({@code null} : aucune)
 * @param rules              règles de routage par champ DICOM, dans l'ordre : la première qui correspond s'applique
 */
public record DicomInputConfig(
        String bindAddress,
        int port,
        Set<String> allowedCallingAets,
        Map<String, String> routes,
        Path storageDir,
        Duration studyIdleTimeout,
        long minFreeSpace,
        String routingAet,
        List<RoutingRule> rules) {

    /**
     * Forme admise pour un AET de la configuration : elle sert aussi de nom de dossier,
     * d'où un jeu de caractères plus strict que la norme DICOM.
     */
    private static final Pattern SAFE_AET = Pattern.compile("[A-Za-z0-9_\\-]{1,16}");

    public DicomInputConfig {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port DICOM invalide : " + port);
        }
        Objects.requireNonNull(storageDir, "storageDir");
        Objects.requireNonNull(studyIdleTimeout, "studyIdleTimeout");
        if (studyIdleTimeout.isNegative() || studyIdleTimeout.isZero()) {
            throw new IllegalArgumentException("Le délai d'inactivité d'une étude doit être positif");
        }
        if (minFreeSpace < 0) {
            throw new IllegalArgumentException("Espace disque minimal négatif : " + minFreeSpace);
        }
        bindAddress = blankToNull(bindAddress);
        allowedCallingAets = callingAets(allowedCallingAets);
        routes = routes(routes);
        routingAet = blankToNull(routingAet);
        rules = rules == null ? List.of() : List.copyOf(rules);
        requireRouting(routingAet, rules, routes);
    }

    /** Entrée DICOM sans routage par règles. */
    public DicomInputConfig(String bindAddress, int port, Set<String> allowedCallingAets, Map<String, String> routes,
                            Path storageDir, Duration studyIdleTimeout, long minFreeSpace) {
        this(bindAddress, port, allowedCallingAets, routes, storageDir, studyIdleTimeout, minFreeSpace, null,
                List.of());
    }

    /** Vrai si l'AET appelé est une destination connue : route fixe, ou destination de routage. */
    public boolean isKnownCalledAet(String calledAet) {
        String aet = strip(calledAet);
        return aet != null && (routes.containsKey(aet) || aet.equals(routingAet));
    }

    /** Vrai si le partenaire de cette destination DICOM est choisi par les règles. */
    public boolean isRoutingAet(String calledAet) {
        return routingAet != null && routingAet.equals(strip(calledAet));
    }

    /**
     * Règle qui s'applique à cette instance reçue sur la destination de routage : la première qui correspond.
     *
     * @return vide si aucune règle ne correspond
     */
    public Optional<RoutingRule> ruleFor(Attributes dataset) {
        return rules.stream().filter(rule -> rule.matches(dataset)).findFirst();
    }

    /** Vrai si l'émetteur local est autorisé à pousser vers la box. */
    public boolean isCallingAetAllowed(String callingAet) {
        String aet = strip(callingAet);
        return aet != null && allowedCallingAets.contains(aet);
    }

    /** Partenaire désigné par la destination DICOM, s'il existe. */
    public Optional<String> destinationFor(String calledAet) {
        String aet = strip(calledAet);
        return aet == null ? Optional.empty() : Optional.ofNullable(routes.get(aet));
    }

    private static Set<String> callingAets(Set<String> aets) {
        if (aets == null) {
            return Set.of();
        }
        Set<String> checked = new LinkedHashSet<>();
        for (String aet : aets) {
            checked.add(requireAet(aet, "AET appelant autorisé"));
        }
        return Collections.unmodifiableSet(checked);
    }

    /** Routes vérifiées, dans l'ordre de la configuration (journaux stables d'un démarrage à l'autre). */
    private static Map<String, String> routes(Map<String, String> routes) {
        if (routes == null) {
            return Map.of();
        }
        Map<String, String> checked = new LinkedHashMap<>();
        routes.forEach((calledAet, destination) -> {
            String aet = requireAet(calledAet, "destination DICOM");
            RoutingRule.requireDestination(destination, "Destination DICOM " + aet);
            if (checked.put(aet, destination) != null) {
                throw new IllegalArgumentException("Destination DICOM déclarée deux fois : " + aet);
            }
        });
        return Collections.unmodifiableMap(checked);
    }

    /** Routage par règles : une destination de routage va avec au moins une règle, et réciproquement. */
    private static void requireRouting(String routingAet, List<RoutingRule> rules, Map<String, String> routes) {
        if (routingAet == null) {
            if (!rules.isEmpty()) {
                throw new IllegalArgumentException("Règles de routage sans destination DICOM de routage (routing-aet)");
            }
            return;
        }
        requireAet(routingAet, "destination DICOM de routage");
        if (routes.containsKey(routingAet)) {
            throw new IllegalArgumentException("Destination DICOM " + routingAet
                    + " déclarée à la fois comme route et comme destination de routage");
        }
        if (rules.isEmpty()) {
            throw new IllegalArgumentException("Destination de routage " + routingAet + " sans règle");
        }
        Set<String> names = new HashSet<>();
        for (RoutingRule rule : rules) {
            if (!names.add(rule.name())) {
                throw new IllegalArgumentException("Deux règles de routage portent le même nom : " + rule.name());
            }
        }
    }

    /** @return l'AET sans les espaces qui l'entourent */
    private static String requireAet(String aet, String what) {
        String stripped = strip(aet);
        if (stripped == null || !SAFE_AET.matcher(stripped).matches()) {
            throw new IllegalArgumentException(
                    what + " invalide : « " + aet + " » (1 à 16 caractères parmi A-Z, a-z, 0-9, _ et -)");
        }
        return stripped;
    }

    private static String strip(String value) {
        return value == null ? null : value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
