package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Garde-fous de publication : un document ne retire pas sans le dire ce que le document en vigueur donne à une box. */
class ConfigurationPublicationTest {

    private static final Instant NOW = Instant.parse("2026-11-17T10:00:00Z");
    private static final Organization ORG = new Organization("chu-exemple", HybridKeyPair.generate());
    private static final CentralConfiguration.Target ALL = CentralConfiguration.Target.everyone();
    private static final CentralConfiguration.Priority PRIORITY = new CentralConfiguration.Priority(5, List.of());
    private static final CentralConfiguration.Dicom DICOM = new CentralConfiguration.Dicom("IU_NORD", List.of(),
            List.of(), List.of());
    private static final CentralConfiguration.History HISTORY = new CentralConfiguration.History(3650, null);

    private final SignedDocument nord = enrolled("Nord");
    private final SignedDocument sud = enrolled("Sud");

    private static SignedDocument enrolled(String name) {
        return ORG.enroll(EnrollmentRequest.create(HybridKeyPair.generate(), UUID.randomUUID(), name, Map.of(), NOW),
                NOW, Duration.ofDays(30), 1);
    }

    private static BoxEntry entry(SignedDocument document) {
        return Json.read(document.payload(), BoxEntry.class, "Entrée");
    }

    private static CentralConfiguration document(long sequence, CentralConfiguration.Target target,
                                                 CentralConfiguration.Dicom dicom,
                                                 CentralConfiguration.History history) {
        return CentralConfiguration.draft(ORG.id(), target, sequence, NOW, null, null, PRIORITY, null, dicom, history);
    }

    private void publish(CentralConfiguration document, CentralConfiguration... published) {
        document.checkPublication(List.of(published), List.of(entry(nord), entry(sud)), NOW);
    }

    @Test
    void theFormerRoutingBlockIsRefused() {
        CentralConfiguration.Routing routing = new CentralConfiguration.Routing(List.of(new CentralConfiguration.Rule(
                "chu", null, Map.of("Modality", "CT"), null, List.of("box-b"))));

        assertThatThrownBy(() -> publish(CentralConfiguration.draft(ORG.id(), ALL, 1, NOW, null, null, null, routing)))
                .isInstanceOf(TrustException.class).hasMessageContaining("« routing » retiré");
    }

    @Test
    void aDicomBlockWithoutTheAetOfTheBoxIsRefused() {
        assertThatThrownBy(() -> publish(document(1, ALL, new CentralConfiguration.Dicom(null, null, null, null),
                null))).isInstanceOf(TrustException.class).hasMessageContaining("sans AET de la box");
    }

    @Test
    void aDocumentThatWouldRemoveTheDicomConfigurationOfABoxNamesIt() {
        CentralConfiguration inForce = document(1, ALL, DICOM, null);

        assertThatThrownBy(() -> publish(document(2, ALL, null, null), inForce))
                .hasMessageContaining("« Nord »").hasMessageContaining("« Sud »").hasMessageContaining("refuseraient");
        CentralConfiguration.Target onlyNord = CentralConfiguration.Target.of(List.of(entry(nord).boxId()));
        assertThatThrownBy(() -> publish(document(2, onlyNord, null, null), inForce))
                .hasMessageContaining("« Nord », qui refuserait ").hasMessageNotContaining("Sud");
        assertThatCode(() -> publish(document(2, ALL, DICOM, null), inForce)).doesNotThrowAnyException();
    }

    @Test
    void aDocumentThatWouldShortenAKeptHistoryIsRefused() {
        CentralConfiguration inForce = document(1, ALL, DICOM, HISTORY);

        assertThatThrownBy(() -> publish(document(2, ALL, DICOM, null), inForce))
                .hasMessageContaining("durée de conservation").hasMessageContaining("« Nord », « Sud »");
        assertThatCode(() -> publish(document(2, ALL, DICOM, HISTORY), inForce)).doesNotThrowAnyException();
    }

    @Test
    void onlyTheDocumentInForceAndTheActiveBoxesCount() {
        CentralConfiguration former = document(1, ALL, DICOM, HISTORY);
        CentralConfiguration inForce = document(2, ALL, null, null);
        assertThatCode(() -> publish(document(3, ALL, null, null), inForce, former))
                .as("déjà retirée par le document en vigueur").doesNotThrowAnyException();

        BoxEntry revoked = entry(ORG.revoke(nord, NOW, "remplacée"));
        assertThatCode(() -> document(2, ALL, null, null).checkPublication(List.of(former), List.of(revoked), NOW))
                .as("box révoquée").doesNotThrowAnyException();
    }
}
