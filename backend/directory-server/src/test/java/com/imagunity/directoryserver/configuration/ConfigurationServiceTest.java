package com.imagunity.directoryserver.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.configuration.ConfigurationCompiler;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directoryserver.TestDatabase;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.entries.EntryStore;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Publication des documents de configuration : clé du responsable remplacée, filtres sans l'effet attendu. */
class ConfigurationServiceTest {

    private final Organization current = new Organization("chu-exemple", HybridKeyPair.generate());
    private final DataSource database = TestDatabase.create();
    private final Clock clock = Clock.systemUTC();
    private final ConfigurationStore store = new ConfigurationStore(database);
    private final PublishedBoxes boxes = new PublishedBoxes(new EntryStore(database), "chu-exemple",
            current.publicKey(), clock);
    private final ConfigurationService service = new ConfigurationService(store, boxes, "chu-exemple",
            current.publicKey(), clock);
    private final AdminService admin = new AdminService(service, store, boxes, "chu-exemple", clock);

    private static CentralConfiguration configuration(long sequence) {
        return CentralConfiguration.draft("chu-exemple", CentralConfiguration.Target.everyone(), sequence,
                Instant.now(), null, null, new CentralConfiguration.Priority(3, List.of()), null);
    }

    @Test
    void aDocumentSignedWithTheFormerKeyBlocksNeitherThePageNorThePublication() {
        Organization former = new Organization("chu-exemple", HybridKeyPair.generate());
        store.save(7, former.signConfiguration(configuration(7)), clock.instant(), clock.instant());

        assertThat(admin.state().documents()).isEmpty();
        assertThat(admin.state().nextSequence()).as("la numérotation continue").isEqualTo(8);
        CentralConfiguration draft = admin.draft(new AdminService.DraftRequest(CentralConfiguration.Target.everyone(),
                null, null, new CentralConfiguration.Priority(3, List.of()), null, null, null));
        service.publish(current.signConfiguration(draft));

        assertThat(admin.state().documents()).extracting(AdminService.DocumentView::sequence).containsExactly(8L);
    }

    private static CentralConfiguration.Priority priority(String field, String pattern) {
        return new CentralConfiguration.Priority(5, List.of(
                new CentralConfiguration.Rule("regle", 1, Map.of(field, pattern), null, null)));
    }

    private static CentralConfiguration.Dicom route(String field, String pattern) {
        return new CentralConfiguration.Dicom("IMAGUNITY",
                List.of(new CentralConfiguration.Node("pacs", "PACS", "10.0.0.1", 104, true, true)),
                List.of(new CentralConfiguration.Route("sortie", List.of(), null, null, Map.of(field, pattern),
                        List.of(UUID.randomUUID().toString()))), List.of());
    }

    private void assertNotPublished(CentralConfiguration.Priority priority, CentralConfiguration.Dicom dicom,
                                    String rule, String reason) {
        assertThatThrownBy(() -> admin.draft(new AdminService.DraftRequest(CentralConfiguration.Target.everyone(),
                null, null, priority, null, dicom, null))).isInstanceOf(InvalidDocumentException.class)
                .hasMessageContaining(rule).hasMessageContaining(reason);
        CentralConfiguration signed = CentralConfiguration.draft("chu-exemple", CentralConfiguration.Target.everyone(),
                20, clock.instant(), null, null, priority, null, dicom);
        assertThatThrownBy(() -> service.publish(current.signConfiguration(signed)))
                .isInstanceOf(InvalidDocumentException.class).hasMessageContaining(reason);
        assertThatCode(() -> ConfigurationCompiler.compile(signed))
                .as("une box garde un tel document, publié par une version antérieure").doesNotThrowAnyException();
    }

    @Test
    void aNegationThatWouldBeReadAsTextIsNotPublished() {
        assertNotPublished(priority("Modality", "!MR|!CT"), null, "Règle de priorité regle", "« !MR|CT »");
        assertNotPublished(null, route("Modality", "MR| !CT"), "Route sortante sortie", "« ! »");
        assertNotPublished(priority("Modality", "!!CT"), null, "Règle de priorité regle", "« ! »");
    }

    @Test
    void aNegatedListOfValuesIsPublished() {
        assertThatCode(() -> admin.draft(new AdminService.DraftRequest(CentralConfiguration.Target.everyone(), null,
                null, priority("Modality", " !MR|CT"), null, route("SeriesDescription", "*URGENT!*|A"), null)))
                .doesNotThrowAnyException();
    }

    @Test
    void aFieldTheBoxCannotEvaluateIsNotPublished() {
        assertNotPublished(priority("TransferSyntaxUID", "1.2*"), null, "Règle de priorité regle", "TransferSyntaxUID");
        assertNotPublished(null, route("RequestAttributesSequence", "!"), "Route sortante sortie", "inutilisable");
        assertNotPublished(priority("PixelData", "!"), null, "Règle de priorité regle", "inutilisable");
        assertThatCode(() -> admin.draft(new AdminService.DraftRequest(CentralConfiguration.Target.everyone(), null,
                null, priority("SOPClassUID", "1.2*"), null, route("Rows", "512"), null)))
                .as("texte, identifiant ou nombre").doesNotThrowAnyException();
    }

    @Test
    void aTrialWithoutPriorityRulesGivesNoPriority() {
        AdminService.DraftRequest routesOnly = new AdminService.DraftRequest(CentralConfiguration.Target.everyone(),
                null, null, null, null, route("Modality", "CT"), null);
        assertThat(admin.trial(routesOnly, Map.of("Modality", "CT"))).isEqualTo(new AdminService.Trial(0, null));
    }
}
