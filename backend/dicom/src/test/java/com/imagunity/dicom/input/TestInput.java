package com.imagunity.dicom.input;

import com.imagunity.rules.DicomCondition;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;

/**
 * Entrée DICOM de test, à la place de la configuration centrale : émetteurs admis (par AET), destinations fixes par AET
 * appelé, et routage par champ DICOM sur un AET appelé.
 */
public final class TestInput implements CentralInput {

    /** Routage par champ : les instances qui remplissent {@code condition} vont aux partenaires {@code to}. */
    public record Rule(DicomCondition condition, List<String> to) {

        public Rule(Map<String, String> and, List<String> to) {
            this(DicomCondition.of("Règle d'essai", and, null), to);
        }
    }

    private final Set<String> calling;
    private final Map<String, String> routes;
    private final String routingAet;
    private final List<Rule> rules;

    private TestInput(Set<String> calling, Map<String, String> routes, String routingAet, List<Rule> rules) {
        this.calling = Set.copyOf(calling);
        this.routes = Map.copyOf(routes);
        this.routingAet = routingAet;
        this.rules = List.copyOf(rules);
    }

    /** Émetteurs admis et destinations fixes : AET appelé → partenaire. */
    public static TestInput of(Set<String> calling, Map<String, String> routes) {
        return new TestInput(calling, routes, null, List.of());
    }

    /** Même entrée, avec un routage par champ DICOM sur {@code aet} : la première règle qui correspond s'applique. */
    public TestInput routing(String aet, Rule... rules) {
        return new TestInput(calling, routes, aet, List.of(rules));
    }

    /** Fournisseur à donner à {@link DicomStoreScp#central}. */
    public Supplier<Optional<CentralInput>> supplier() {
        Optional<CentralInput> input = Optional.of(this);
        return () -> input;
    }

    @Override
    public boolean callingAllowed(String callingAet, InetAddress from) {
        return callingAet != null && calling.contains(callingAet);
    }

    @Override
    public boolean calledKnown(String calledAet) {
        return routes.containsKey(calledAet) || calledAet.equals(routingAet);
    }

    @Override
    public List<String> destinations(String source, String calledAet, Attributes dataset) {
        String fixed = routes.get(calledAet);
        if (fixed != null) {
            return List.of(fixed);
        }
        if (calledAet.equals(routingAet)) {
            return rules.stream().filter(r -> r.condition().matches(dataset)).findFirst().map(Rule::to)
                    .orElseThrow(() -> new RouteRefusedException("Aucune règle de routage ne correspond à cette "
                            + "instance"));
        }
        throw new RouteRefusedException("Destination inconnue : " + calledAet);
    }
}
