package com.imagunity.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.CentralConfiguration;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Une box qui restitue à plusieurs PACS : la panne de l'un ne retient pas les examens des autres. */
class SeveralPacsScenarioTest {

    private static CentralConfiguration.Node node(String name, FakePacs pacs) {
        return new CentralConfiguration.Node(name, pacs.aet, "127.0.0.1", pacs.port, false, true);
    }

    private static CentralConfiguration.Route route(String name, String modality) {
        return new CentralConfiguration.Route(name, List.of(), null, Map.of("Modality", modality), Map.of(),
                List.of(name));
    }

    @Test
    void aFrozenPacsDoesNotHoldTheExamsOfTheOthers() throws Exception {
        try (Bench bench = new Bench(); FakePacs mr = new FakePacs("PACS_IRM").start()) {
            Box a = bench.box(Box.Spec.of("box-a").route("IU_TO_B", "box-b"));
            Box b = bench.box(Box.Spec.of("box-b"));
            bench.connect(a, b);
            long sequence = bench.responsible.configure(b, new CentralConfiguration.Dicom(b.aet(),
                    List.of(node("scanner", b.pacs), node("irm", mr)), List.of(),
                    List.of(route("scanner", "CT"), route("irm", "MR"))), null);
            Waits.await(() -> b.console.configurationSequence() == sequence, "deux PACS configurés");
            b.pacs.freeze();
            Studies.Study first = Studies.ct(1, 2);
            Studies.Study second = Studies.ct(1, 2);
            Studies.Study urgent = Studies.study("MR", "CHU SYNTHETIQUE", 1, 2, 64);
            for (Studies.Study study : List.of(first, second)) {
                assertThat(a.cstore("IU_TO_B", study)).containsOnly(0);
                a.console.awaitSent(study.uid(), "ANNOUNCED");
            }

            assertThat(a.cstore("IU_TO_B", urgent)).containsOnly(0);
            a.console.awaitSent(urgent.uid(), "ACKNOWLEDGED", 1, Duration.ofSeconds(40));

            assertThat(mr.study(urgent.uid())).hasSize(2);
            assertThat(b.pacs.size()).isZero();
            assertThat(b.console.awaitedPacs(second.uid())).as("occupé n'est pas en panne").isEmpty();
            b.pacs.thaw();
            a.console.awaitSent(first.uid(), "ACKNOWLEDGED");
            a.console.awaitSent(second.uid(), "ACKNOWLEDGED");
            assertThat(b.pacs.size()).isEqualTo(4);
        }
    }
}
