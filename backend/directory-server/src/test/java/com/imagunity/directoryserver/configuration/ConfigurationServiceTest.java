package com.imagunity.directoryserver.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directoryserver.TestDatabase;
import com.imagunity.directoryserver.entries.EntryStore;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Documents de configuration signés avec une clé du responsable depuis remplacée. */
class ConfigurationServiceTest {

    private static CentralConfiguration configuration(long sequence) {
        return CentralConfiguration.draft("chu-exemple", CentralConfiguration.Target.everyone(), sequence,
                Instant.now(), null, null, new CentralConfiguration.Priority(3, List.of()), null);
    }

    @Test
    void aDocumentSignedWithTheFormerKeyBlocksNeitherThePageNorThePublication() {
        Organization former = new Organization("chu-exemple", HybridKeyPair.generate());
        Organization current = new Organization("chu-exemple", HybridKeyPair.generate());
        DataSource database = TestDatabase.create();
        Clock clock = Clock.systemUTC();
        ConfigurationStore store = new ConfigurationStore(database);
        store.save(7, former.signConfiguration(configuration(7)), clock.instant(), clock.instant());
        PublishedBoxes boxes = new PublishedBoxes(new EntryStore(database), "chu-exemple", current.publicKey(), clock);
        ConfigurationService service = new ConfigurationService(store, boxes, "chu-exemple", current.publicKey(),
                clock);
        AdminService admin = new AdminService(service, store, boxes, "chu-exemple", clock);

        assertThat(admin.state().documents()).isEmpty();
        assertThat(admin.state().nextSequence()).as("la numérotation continue").isEqualTo(8);
        CentralConfiguration draft = admin.draft(new AdminService.DraftRequest(CentralConfiguration.Target.everyone(),
                null, null, new CentralConfiguration.Priority(3, List.of()), null, null));
        service.publish(current.signConfiguration(draft));

        assertThat(admin.state().documents()).extracting(AdminService.DocumentView::sequence).containsExactly(8L);
    }
}
