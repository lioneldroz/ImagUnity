package com.imagunity.dicom.input;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Instances restées sur le disque à l'arrêt de la box, reprises au démarrage ou dès que la configuration centralisée
 * accepte leur AET appelé.
 */
final class PendingInstances {

    private static final System.Logger LOG = System.getLogger(PendingInstances.class.getName());

    private final IncomingStore store;
    private final StudyAssembler assembler;
    private final CentralAccess central;
    /**
     * Instances dont l'AET appelé n'est pas (encore) accepté par la configuration centralisée. Remplie avant le
     * lancement du planificateur de l'entrée DICOM, puis lue et modifiée par son seul fil.
     */
    private List<IncomingStore.Recovered> waiting = List.of();

    PendingInstances(IncomingStore store, StudyAssembler assembler, CentralAccess central) {
        this.store = store;
        this.assembler = assembler;
        this.central = central;
    }

    /**
     * Rattache à leur étude les instances restées sur le disque. Celles dont l'AET appelé n'est pas accepté attendent
     * que la configuration centralisée le décrive ({@link #resumeAccepted()}). Une instance rangée sans partenaire
     * (ancienne version de la box, quand la configuration locale le donnait) est ignorée.
     */
    void resumeFromDisk() throws IOException {
        List<IncomingStore.Recovered> found = new ArrayList<>();
        int withoutPartner = 0;
        for (IncomingStore.Recovered r : store.recover()) {
            if (r.destination() == null) {
                withoutPartner++;
            } else {
                found.add(r);
            }
        }
        if (withoutPartner > 0) {
            LOG.log(Level.WARNING, "{0} instance(s) en attente sans partenaire (ancienne version) : ignorée(s)",
                    withoutPartner);
        }
        waiting = resume(found);
        Map<String, Integer> byAet = new TreeMap<>();
        waiting.forEach(r -> byAet.merge(r.calledAet(), 1, Integer::sum));
        byAet.forEach((aet, count) -> LOG.log(Level.WARNING, "{0} instance(s) en attente pour la destination {1}, que "
                + "la configuration centrale ne décrit pas : reprise(s) dès qu''elle la décrira", count, aet));
    }

    /** Reprend les instances en attente dont la configuration centralisée accepte désormais l'AET appelé. */
    void resumeAccepted() {
        if (!waiting.isEmpty()) {
            waiting = resume(waiting);
        }
    }

    /**
     * Rattache à leur étude les instances dont l'AET appelé est accepté.
     *
     * @return les autres, à garder en attente
     */
    private List<IncomingStore.Recovered> resume(List<IncomingStore.Recovered> instances) {
        Optional<CentralInput> c = central.current();
        List<IncomingStore.Recovered> refused = new ArrayList<>();
        int resumed = 0;
        for (IncomingStore.Recovered r : instances) {
            if (!CentralAccess.accepts(c, r.calledAet())) {
                refused.add(r);
            } else if (Files.exists(r.instance().file())) {
                assembler.add(r.calledAet(), r.destination(), null, r.studyInstanceUid(), r.instance());
                resumed++;
            }
        }
        if (resumed > 0) {
            LOG.log(Level.INFO, "{0} instance(s) en attente reprise(s) ; {1} étude(s) en cours", resumed,
                    assembler.pendingStudies());
        }
        return refused;
    }
}
