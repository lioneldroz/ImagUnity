package com.imagunity.configuration;

import com.imagunity.directory.NodeCheck;
import java.time.Instant;
import java.util.List;

/** État de la configuration centralisée appliquée par la box, montré par la console. */
public interface CentralConfigurationStatus {

    /**
     * @param sequence     version appliquée, ou 0 (aucune)
     * @param issuedAt     date d'émission de la version appliquée
     * @param author       auteur déclaré
     * @param comment      motif déclaré
     * @param appliedAt    date d'application
     * @param priority     vrai si la version fixe les règles de priorité
     * @param routing      vrai si elle contient l'ancien bloc de routage, ignoré
     * @param routingRules ancien bloc de routage (noms et partenaires), signalé mais plus appliqué
     * @param refused      version refusée plus récente que celle appliquée, ou 0
     * @param refusal      raison du refus
     * @param checkedAt    dernière lecture des documents publiés
     * @param error        dernière erreur de lecture (annuaire injoignable…)
     * @param groups       groupes de la box, d'après son entrée d'annuaire
     * @param devices      nœuds et routes DICOM centraux (appareils avec ce que la box en constate, routes),
     *                     ou {@code null} si le document n'en porte pas
     */
    record View(long sequence, Instant issuedAt, String author, String comment,
                Instant appliedAt, boolean priority, boolean routing, List<String> routingRules, long refused,
                String refusal, Instant checkedAt, String error, List<String> groups, Dicom devices) {
    }

    /**
     * Configuration DICOM centrale appliquée, pour la console.
     *
     * @param aet              AET de la box fixé par la configuration, ou {@code null}
     * @param echoEveryMinutes intervalle entre deux essais de connexion d'une même destination
     */
    record Dicom(String aet, List<Node> nodes, List<Route> outgoing, List<Route> incoming, long echoEveryMinutes) {

        public Dicom {
            nodes = List.copyOf(nodes);
            outgoing = List.copyOf(outgoing);
            incoming = List.copyOf(incoming);
        }
    }

    /**
     * Appareil du site.
     *
     * @param check ce que la box en a constaté (essais de connexion, envois reçus), ou {@code null}
     */
    record Node(String name, String aet, String host, Integer port, boolean source, boolean destination,
                NodeCheck check) {
    }

    /**
     * Route : envoi (d'appareils vers des box, {@code from} = noms d'appareils, {@code to} = identifiants de box) ou
     * réception (de box vers des PACS, {@code from} = identifiants de box, {@code to} = noms d'appareils). Liste
     * {@code from} vide : toute source.
     *
     * @param calledAet AET appelé exigé (envoi), ou {@code null}
     * @param filter    filtre DICOM en clair, ou {@code null} s'il n'y en a pas
     */
    record Route(String name, List<String> from, String calledAet, String filter, List<String> to) {

        public Route {
            from = List.copyOf(from);
            to = List.copyOf(to);
        }
    }

    View status();
}
