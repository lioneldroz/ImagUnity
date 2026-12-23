package com.imagunity.directory;

import com.imagunity.directory.CentralConfiguration.Dicom;
import com.imagunity.directory.CentralConfiguration.Node;
import com.imagunity.directory.CentralConfiguration.Route;
import com.imagunity.directory.CentralConfiguration.Rule;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Contrôles d'une {@link CentralConfiguration} : sa forme, et les garde-fous de sa publication. */
final class ConfigurationChecks {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    /** AET : 1 à 16 caractères sûrs (ils servent aussi de noms de dossiers dans la box). */
    private static final Pattern AET = Pattern.compile("[A-Za-z0-9_\\-]{1,16}");
    private static final Pattern TIME = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");
    /** Nœuds et routes au plus, par document. */
    static final int MAX_DICOM_ITEMS = 64;

    private ConfigurationChecks() {
    }

    /** Forme du document : voir {@link CentralConfiguration#checkShape}. */
    static void shape(CentralConfiguration c) {
        if (!CentralConfiguration.TYPE.equals(c.type())) {
            throw new DirectoryException("Document de type « " + c.type() + " », configuration attendue");
        }
        if (!Suite.ID.equals(c.suite())) {
            throw new DirectoryException("Configuration : suite non prise en charge " + c.suite());
        }
        if (c.sequence() < 1 || c.sequence() > CentralConfiguration.MAX_SEQUENCE) {
            throw new DirectoryException("Configuration : numéro de version invalide " + c.sequence());
        }
        if (c.priority() == null && c.routing() == null && c.dicom() == null && c.history() == null) {
            throw new DirectoryException("Configuration vide : ni priorité, ni routage, ni configuration DICOM, ni "
                    + "conservation de l'historique");
        }
        if (c.dicom() != null) {
            checkDicom(c.dicom());
        }
        if (c.history() != null) {
            checkHistory(c.history());
        }
        if (c.priority() != null) {
            Integer byDefault = c.priority().defaultPriority();
            if (byDefault != null && (byDefault < 1 || byDefault > 9)) {
                throw new DirectoryException("Configuration : priorité par défaut hors de 1 à 9");
            }
            checkRules(c.priority().rules(), "priorité", true);
        }
        if (c.routing() != null) {
            checkRules(c.routing().rules(), "routage", false);
        }
    }

    private static void checkHistory(CentralConfiguration.History history) {
        Integer days = history.keepDays();
        if (days == null || days < CentralConfiguration.History.MIN_DAYS
                || days > CentralConfiguration.History.MAX_DAYS) {
            throw new DirectoryException("Historique : conservation de " + CentralConfiguration.History.MIN_DAYS + " à "
                    + CentralConfiguration.History.MAX_DAYS + " jours (« keepDays » : " + days + ")");
        }
        if (history.purgeAt() != null && !TIME.matcher(history.purgeAt()).matches()) {
            throw new DirectoryException("Historique : heure de purge invalide « " + history.purgeAt()
                    + " » (HH:mm, de 00:00 à 23:59)");
        }
    }

    /** Garde-fous de publication : voir {@link CentralConfiguration#checkPublication}. */
    static void publication(CentralConfiguration c, Collection<CentralConfiguration> published,
                            Collection<BoxEntry> boxes, Instant now) {
        if (c.routing() != null) {
            throw new DirectoryException("Bloc « routing » retiré : décrire les routes dans la configuration DICOM "
                    + "de chaque box (routes sortantes, avec leurs filtres)");
        }
        if (c.dicom() != null && c.dicom().aet() == null) {
            throw new DirectoryException("Configuration DICOM sans AET de la box : la box ne pourrait rien restituer");
        }
        if (c.dicom() == null) {
            List<String> cut = losing(CentralConfiguration::dicom, c, published, boxes, now);
            if (!cut.isEmpty()) {
                throw new DirectoryException("Document sans configuration DICOM : il remplacerait celle de "
                        + String.join(", ", cut) + ", qui refuserai" + (cut.size() > 1 ? "ent" : "t")
                        + " alors tout envoi. Viser seulement les autres box, ou publier pour chacune un document avec "
                        + "sa configuration DICOM");
            }
        }
        if (c.history() == null) {
            List<String> reset = losing(CentralConfiguration::history, c, published, boxes, now);
            if (!reset.isEmpty()) {
                throw new DirectoryException("Document sans durée de conservation de l'historique : il remplacerait "
                        + "celle de " + String.join(", ", reset) + ", et un historique à garder pourrait être effacé. "
                        + "Reprendre le bloc « history » du document en vigueur, ou y fixer une autre durée");
            }
        }
    }

    /** Box actives visées par ce document, dont le document en vigueur a ce bloc : elles le perdraient. */
    private static List<String> losing(Function<CentralConfiguration, ?> block, CentralConfiguration c,
                                       Collection<CentralConfiguration> published, Collection<BoxEntry> boxes,
                                       Instant now) {
        List<String> losing = new ArrayList<>();
        for (BoxEntry box : boxes) {
            if (box.statusAt(now) != BoxEntry.Status.ACTIVE || !c.target().includes(box.boxId(), box.groups())) {
                continue;
            }
            published.stream().filter(p -> p.target().includes(box.boxId(), box.groups()))
                    .max(Comparator.comparingLong(CentralConfiguration::sequence))
                    .filter(p -> block.apply(p) != null)
                    .ifPresent(p -> losing.add("« " + box.displayName() + " »"));
        }
        return losing;
    }

    private static void requireAet(String aet, String what) {
        if (aet == null || !AET.matcher(aet).matches()) {
            throw new DirectoryException(what + " : AET invalide « " + aet + " » (1 à 16 caractères parmi A-Z, a-z, "
                    + "0-9, _ et -)");
        }
    }

    private static void checkDicom(Dicom dicom) {
        if (dicom.aet() != null) {
            requireAet(dicom.aet(), "AET de la box");
        }
        if (dicom.nodes().size() > MAX_DICOM_ITEMS || dicom.outgoing().size() > MAX_DICOM_ITEMS
                || dicom.incoming().size() > MAX_DICOM_ITEMS) {
            throw new DirectoryException("Configuration DICOM : " + MAX_DICOM_ITEMS + " nœuds ou routes au plus");
        }
        Set<String> names = new HashSet<>();
        Set<String> sourceAets = new HashSet<>();
        for (Node node : dicom.nodes()) {
            if (node.name() == null || !NAME.matcher(node.name()).matches()) {
                throw new DirectoryException("Nœud DICOM : nom invalide « " + node.name() + " »");
            }
            if (!names.add(node.name())) {
                throw new DirectoryException("Nœud DICOM en double : " + node.name());
            }
            requireAet(node.aet(), "Nœud " + node.name());
            if (!node.source() && !node.destination()) {
                throw new DirectoryException("Nœud " + node.name() + " : ni source ni destination");
            }
            if (node.host() != null && (node.host().isBlank() || node.host().length() > 253
                    || !node.host().matches("[A-Za-z0-9.:\\-]+"))) {
                throw new DirectoryException("Nœud " + node.name() + " : adresse invalide « " + node.host() + " »");
            }
            if (node.destination() && (node.host() == null || node.port() == null)) {
                throw new DirectoryException("Nœud " + node.name() + " : une destination a une adresse et un port");
            }
            if (node.port() != null && (node.port() < 1 || node.port() > 65535)) {
                throw new DirectoryException("Nœud " + node.name() + " : port hors de 1 à 65535");
            }
            if (node.source() && !sourceAets.add(node.aet())) {
                throw new DirectoryException("Deux nœuds sources ont l'AET " + node.aet());
            }
        }
        checkRoutes(dicom, dicom.outgoing(), true);
        checkRoutes(dicom, dicom.incoming(), false);
    }

    private static void checkRoutes(Dicom dicom, List<Route> routes, boolean outgoing) {
        String what = outgoing ? "Route sortante" : "Route entrante";
        Set<String> names = new HashSet<>();
        for (Route route : routes) {
            if (route.name() == null || !NAME.matcher(route.name()).matches()) {
                throw new DirectoryException(what + " : nom invalide « " + route.name() + " »");
            }
            if (!names.add(route.name())) {
                throw new DirectoryException(what + " en double : " + route.name());
            }
            if (route.to().isEmpty()) {
                throw new DirectoryException(what + " " + route.name() + " : aucune destination");
            }
            if (outgoing) {
                for (String from : route.from()) {
                    if (dicom.node(from).filter(Node::source).isEmpty()) {
                        throw new DirectoryException(what + " " + route.name() + " : « " + from
                                + " » n'est pas un nœud source");
                    }
                }
                if (route.calledAet() != null) {
                    requireAet(route.calledAet(), what + " " + route.name());
                }
                route.to().forEach(box -> requireBox(box, what + " " + route.name()));
            } else {
                route.from().forEach(box -> requireBox(box, what + " " + route.name()));
                if (route.calledAet() != null) {
                    throw new DirectoryException(what + " " + route.name() + " : « calledAet » réservé aux routes "
                            + "sortantes");
                }
                for (String to : route.to()) {
                    if (dicom.node(to).filter(Node::destination).isEmpty()) {
                        throw new DirectoryException(what + " " + route.name() + " : « " + to
                                + " » n'est pas un nœud destination");
                    }
                }
            }
        }
    }

    private static void requireBox(String box, String what) {
        try {
            UUID.fromString(box);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new DirectoryException(what + " : identifiant de box invalide « " + box + " »");
        }
    }

    private static void checkRules(List<Rule> rules, String what, boolean priority) {
        Set<String> names = new HashSet<>();
        for (Rule rule : rules) {
            if (rule.name() == null || !NAME.matcher(rule.name()).matches()) {
                throw new DirectoryException("Règle de " + what + " : nom invalide « " + rule.name() + " »");
            }
            if (!names.add(rule.name())) {
                throw new DirectoryException("Règle de " + what + " en double : " + rule.name());
            }
            if (priority) {
                if (rule.priority() == null || rule.priority() < 1 || rule.priority() > 9) {
                    throw new DirectoryException("Règle de priorité " + rule.name() + " : priorité hors de 1 à 9");
                }
                if (!rule.to().isEmpty()) {
                    throw new DirectoryException("Règle de priorité " + rule.name() + " : « to » réservé au routage");
                }
            } else {
                if (rule.to().isEmpty()) {
                    throw new DirectoryException("Règle de routage " + rule.name() + " : aucun partenaire (« to »)");
                }
                if (rule.priority() != null) {
                    throw new DirectoryException("Règle de routage " + rule.name()
                            + " : « priority » réservé aux règles de priorité");
                }
            }
        }
    }
}
