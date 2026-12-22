package com.imagunity.packaging;

import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.SeriesPriority;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Répartit les instances d'une étude en paquets d'au plus {@code maxPartSize} octets et
 * {@link PackageManifest#MAX_INSTANCES} instances.
 *
 * <p>Règles, par ordre de priorité :
 * <ol>
 *   <li>les séries sont rangées par priorité ({@link SeriesPriority}, 1 d'abord), puis dans l'ordre d'arrivée ; un
 *       changement de priorité ouvre un nouveau paquet, pour que les premiers paquets ne contiennent que les séries
 *       prioritaires (restituées au fil de l'eau chez le destinataire) ;</li>
 *   <li>une série qui tient dans un paquet n'est jamais coupée ;</li>
 *   <li>les séries de même priorité sont regroupées tant que le paquet n'est pas plein ;</li>
 *   <li>une série plus grande qu'un paquet est coupée entre deux instances ;</li>
 *   <li>une instance plus grande qu'un paquet forme à elle seule un paquet.</li>
 * </ol>
 */
final class PartPlanner {

    /** Paquet prévu : ses instances, toutes de séries de cette priorité. */
    static final class Part {

        private final int priority;
        private final List<ReceivedInstance> instances = new ArrayList<>();
        private long size;

        private Part(int priority) {
            this.priority = priority;
        }

        int priority() {
            return priority;
        }

        List<ReceivedInstance> instances() {
            return instances;
        }

        private void add(ReceivedInstance instance) {
            instances.add(instance);
            size += instance.size();
        }
    }

    private record RankedSeries(int priority, List<ReceivedInstance> instances) {

        long size() {
            return instances.stream().mapToLong(ReceivedInstance::size).sum();
        }
    }

    private final long maxPartSize;
    private final SeriesPriority priority;

    PartPlanner(long maxPartSize) {
        this(maxPartSize, SeriesPriority.NONE);
    }

    PartPlanner(long maxPartSize, SeriesPriority priority) {
        this.maxPartSize = maxPartSize;
        this.priority = priority;
    }

    List<Part> plan(List<ReceivedInstance> instances) {
        List<Part> parts = new ArrayList<>();
        for (RankedSeries series : ranked(instances)) {
            Part part = parts.isEmpty() ? null : parts.getLast();
            boolean fitsInOnePart = fits(new Part(series.priority()), series.instances().size(), series.size());
            if (part == null || part.priority() != series.priority()
                    || fitsInOnePart && !fits(part, series.instances().size(), series.size())) {
                part = open(parts, series.priority());
            }
            // Une série trop grande complète le paquet en cours, puis en ouvre d'autres.
            for (ReceivedInstance instance : series.instances()) {
                if (!part.instances().isEmpty() && !fits(part, 1, instance.size())) {
                    part = open(parts, series.priority());
                }
                part.add(instance);
            }
        }
        return parts;
    }

    /** Séries par priorité, puis dans l'ordre d'arrivée. */
    private List<RankedSeries> ranked(List<ReceivedInstance> instances) {
        Map<String, List<ReceivedInstance>> bySeries = instances.stream().collect(
                Collectors.groupingBy(ReceivedInstance::seriesInstanceUid, LinkedHashMap::new, Collectors.toList()));
        return bySeries.values().stream()
                .map(s -> new RankedSeries(
                        Math.clamp(priority.of(s), SeriesPriority.HIGHEST, SeriesPriority.LOWEST), s))
                .sorted(Comparator.comparingInt(RankedSeries::priority)) // tri stable : ordre d'arrivée conservé
                .toList();
    }

    private boolean fits(Part part, int count, long size) {
        return part.size + size <= maxPartSize && part.instances.size() + count <= PackageManifest.MAX_INSTANCES;
    }

    private static Part open(List<Part> parts, int priority) {
        Part part = new Part(priority);
        parts.add(part);
        return part;
    }
}
