package com.imagunity.configuration;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.domain.exam.SeriesPriority;
import com.imagunity.domain.transfer.HistoryPolicy;
import com.imagunity.rules.DicomCondition;
import com.imagunity.rules.DicomRouting;
import com.imagunity.rules.PriorityRule;
import com.imagunity.rules.PriorityRules;
import java.time.LocalTime;
import java.util.List;

/**
 * Règles et configuration DICOM d'un document de configuration centrale, compilées. Sert à la box, qui les applique, et
 * au service d'annuaire, qui les vérifie avant publication : ce qu'il accepte est ce que la box appliquera.
 */
public final class ConfigurationCompiler {

    private static final String PRIORITY_RULE = "Règle de priorité ";

    /**
     * Règles et configuration DICOM compilées d'un document.
     *
     * @param priority {@code null} si le document n'en porte pas
     * @param dicom    {@code null} si le document n'en porte pas
     * @param history  celle par défaut si le document n'en fixe pas
     */
    public record Compiled(PriorityRules priority, DicomRouting dicom, HistoryPolicy history) {
    }

    private ConfigurationCompiler() {
    }

    /**
     * Compile un document. L'ancien bloc {@code routing} est laissé de côté : plus aucune box ne l'applique.
     *
     * @throws IllegalArgumentException au premier élément invalide
     */
    public static Compiled compile(CentralConfiguration configuration) {
        return new Compiled(priority(configuration.priority()), dicom(configuration.dicom()),
                history(configuration.history()));
    }

    private static HistoryPolicy history(CentralConfiguration.History history) {
        if (history == null) {
            return HistoryPolicy.DEFAULT;
        }
        return new HistoryPolicy(history.keepDays(), history.purgeAt() == null ? HistoryPolicy.DEFAULT.purgeAt()
                : LocalTime.parse(history.purgeAt()));
    }

    private static PriorityRules priority(CentralConfiguration.Priority priority) {
        if (priority == null) {
            return null;
        }
        return new PriorityRules(priority.defaultPriority() == null ? SeriesPriority.DEFAULT
                : priority.defaultPriority(), priority.rules().stream().map(r -> new PriorityRule(r.name(),
                        r.priority(), DicomCondition.of(PRIORITY_RULE + r.name(), r.and(), r.or()))).toList());
    }

    /**
     * Configuration DICOM compilée, ou {@code null} si le document n'en porte pas.
     *
     * @throws IllegalArgumentException au premier élément invalide
     */
    public static DicomRouting dicom(CentralConfiguration.Dicom dicom) {
        if (dicom == null) {
            return null;
        }
        return DicomRouting.compile(dicom.aet(), dicom.nodes().stream().map(n -> new DicomRouting.Node(n.name(),
                        n.aet(), n.host(), n.port(), n.source(), n.destination())).toList(),
                routes(dicom.outgoing()), routes(dicom.incoming()));
    }

    /**
     * Refuse un filtre admis par la box mais sans l'effet attendu ({@link DicomCondition#requireEffective}). Avant une
     * publication seulement : une box qui refuserait un document déjà publié n'aurait plus de routes.
     *
     * @throws IllegalArgumentException au premier filtre concerné
     */
    public static void requireEffectiveFilters(CentralConfiguration configuration) {
        Compiled compiled = compile(configuration);
        if (compiled.priority() != null) {
            compiled.priority().rules().forEach(r -> r.condition().requireEffective(PRIORITY_RULE + r.name()));
        }
        if (compiled.dicom() != null) {
            compiled.dicom().outgoing().forEach(r -> r.condition().requireEffective("Route sortante " + r.name()));
            compiled.dicom().incoming().forEach(r -> r.condition().requireEffective("Route entrante " + r.name()));
        }
    }

    private static List<DicomRouting.RouteSpec> routes(List<CentralConfiguration.Route> routes) {
        return routes.stream().map(r -> new DicomRouting.RouteSpec(r.name(), r.from(), r.calledAet(), r.and(), r.or(),
                r.to())).toList();
    }
}
