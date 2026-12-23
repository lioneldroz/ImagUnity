package com.imagunity.api.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.api.MemoryRepositories;
import com.imagunity.api.Providers;
import com.imagunity.api.box.BoxProperties;
import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.EntryCache;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.peer.Peer;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.PairingService;
import com.imagunity.transport.DisabledTransport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DirectoryControllerTest {

    private static final Instant NOW = Instant.parse("2026-11-12T10:00:00Z");
    private final Clock clock = Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC);
    private final Organization organization = new Organization("chu-exemple", HybridKeyPair.generate());
    private final BoxIdentity me = new BoxIdentity(UUID.randomUUID(), HybridKeyPair.generate());
    private final BoxIdentity partner = new BoxIdentity(UUID.randomUUID(), HybridKeyPair.generate());

    /** Transport : adresse de contact de cette box, connexions demandées. */
    private static final class Transport implements com.imagunity.transport.TransportPort {
        final List<String> joined = new java.util.ArrayList<>();
        boolean noAddress;

        @Override
        public String contactAddress() {
            if (noAddress) {
                throw new com.imagunity.transport.TransportException("transport désactivé");
            }
            return "simplex:/contact#box-a";
        }

        @Override
        public void connect(String link) {
            joined.add(link);
        }

        @Override
        public void sendMessage(com.imagunity.transport.PeerId peer, String text) {
        }

        @Override
        public long sendFile(com.imagunity.transport.PeerId peer, java.nio.file.Path file) {
            return 0;
        }

        @Override
        public void receiveFile(long fileId, java.nio.file.Path target) {
        }

        @Override
        public void addListener(java.util.function.Consumer<com.imagunity.transport.TransportEvent> listener) {
        }

        @Override
        public void close() {
        }
    }

    private final Transport transport = new Transport();
    private final MemoryRepositories.Peers peers = new MemoryRepositories.Peers();
    private final BoxIdentity silent = new BoxIdentity(UUID.randomUUID(), HybridKeyPair.generate());
    private final BoxIdentity revoked = new BoxIdentity(UUID.randomUUID(), HybridKeyPair.generate());

    private LocalDirectory directory() {
        EntryCache noCache = new EntryCache() {
            @Override
            public void save(UUID boxId, long serial, SignedDocument document, Instant fetchedAt) {
            }

            @Override
            public List<SignedDocument> entries() {
                return List.of();
            }
        };
        LocalDirectory directory = new LocalDirectory(new EntryVerifier("chu-exemple", organization.publicKey(),
                SerialMemory.inMemory(), clock), noCache, clock);
        SignedDocument revokedEntry = organization.enroll(EnrollmentRequest.create(revoked.keys(), revoked.boxId(),
                "Site D", Map.of("iu", "simplex:/contact#d"), NOW), NOW, Duration.ofDays(30), 1);
        directory.synchronize(() -> List.of(
                organization.enroll(EnrollmentRequest.create(partner.keys(), partner.boxId(), "Site B",
                        Map.of("iu", "simplex:/contact#b"), NOW), NOW, Duration.ofDays(30), 1),
                organization.enroll(EnrollmentRequest.create(me.keys(), me.boxId(), "Site A",
                        Map.of("iu", "simplex:/contact#a"), NOW), NOW, Duration.ofDays(30), 1),
                organization.enroll(EnrollmentRequest.create(silent.keys(), silent.boxId(), "Site C", Map.of(), NOW),
                        NOW, Duration.ofDays(30), 1),
                organization.revoke(revokedEntry, NOW, "Box volée")));
        return directory;
    }

    private DirectoryController controller(boolean enabled) {
        return new DirectoryController(
                enabled ? Providers.of(BoxIdentity.class, me) : Providers.none(BoxIdentity.class),
                enabled ? Providers.of(LocalDirectory.class, directory()) : Providers.none(LocalDirectory.class),
                new BoxProperties("box-a"), clock, transport, peers,
                Providers.none(EnrollmentProgress.class));
    }

    private PairingController pairing(LocalDirectory directory) {
        return new PairingController(
                directory != null ? Providers.of(BoxIdentity.class, me) : Providers.none(BoxIdentity.class),
                directory != null ? Providers.of(LocalDirectory.class, directory)
                        : Providers.none(LocalDirectory.class),
                clock, transport, new PairingService(peers, transport, clock, Duration.ofHours(1)), peers);
    }

    @Test
    void showsIdentitySynchronizationAndKnownBoxes() {
        DirectoryViews.DirectoryView view = controller(true).directory();

        assertThat(view.enabled()).isTrue();
        assertThat(view.boxId()).isEqualTo(me.boxId());
        assertThat(view.shortCode()).isEqualTo(me.keys().publicKey().shortCode());
        assertThat(view.lastSync().accepted()).isEqualTo(4);
        assertThat(view.lastSync().error()).isNull();
        assertThat(view.boxes()).extracting(DirectoryViews.BoxView::displayName)
                .containsExactly("Site A", "Site B", "Site C", "Site D");
        assertThat(view.boxes()).extracting(DirectoryViews.BoxView::status).containsExactly(
                BoxEntry.Status.ACTIVE, BoxEntry.Status.ACTIVE, BoxEntry.Status.ACTIVE, BoxEntry.Status.REVOKED);
        assertThat(view.boxes()).extracting(DirectoryViews.BoxView::reachable)
                .containsExactly(true, true, false, true);
        assertThat(view.boxes()).extracting(DirectoryViews.BoxView::encrypted)
                .containsExactly(false, false, false, false);
    }

    @Test
    void withoutDirectoryNothingIsShown() {
        DirectoryController controller = controller(false);

        assertThat(controller.directory().enabled()).isFalse();
        assertThatThrownBy(() -> controller.enrollmentRequest(null)).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void enrollmentRequestIsSignedByTheBox() {
        var response = controller(true).enrollmentRequest(null);
        var named = controller(true).enrollmentRequest("CHU Exemple — site A");

        EnrollmentRequest request = EnrollmentRequest.verify(SignedDocument.fromJson(response.getBody()));
        assertThat(request.boxId()).isEqualTo(me.boxId());
        assertThat(request.transport()).containsEntry("iu", "simplex:/contact#box-a");
        assertThat(request.encryptionKeys()).isEqualTo(me.encryption().publicKey().encoded());
        transport.noAddress = true;
        assertThat(EnrollmentRequest.verify(SignedDocument.fromJson(controller(true).enrollmentRequest(null).getBody()))
                .transport()).isEmpty();
        assertThat(request.displayName()).isEqualTo("box-a");
        assertThat(response.getHeaders().getFirst("Content-Disposition")).contains("demande-" + me.boxId());
        assertThat(EnrollmentRequest.verify(SignedDocument.fromJson(named.getBody())).displayName())
                .isEqualTo("CHU Exemple — site A");
        assertThat(controller(true).enrollmentRequest(" ").getBody()).contains("box-a");
    }

    @Test
    void peersShowTheirDirectoryStatus() {
        MemoryRepositories.Peers peers = new MemoryRepositories.Peers();
        peers.save(new Peer("box-b", 5, "box-b", NOW).boundTo(partner.boxId()));
        peers.save(new Peer("box-c", 6, "box-c", NOW));
        PeerController controller = new PeerController(new PairingService(peers, new DisabledTransport(), clock,
                Duration.ofHours(1)), Providers.of(LocalDirectory.class, directory()));

        assertThat(controller.peers()).extracting(PeerController.PeerView::name,
                        PeerController.PeerView::directoryStatus)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("box-b", BoxEntry.Status.ACTIVE),
                        org.assertj.core.groups.Tuple.tuple("box-c", null));
    }

    @Test
    void pairsWithAnActiveBoxOfTheOrganization() {
        DirectoryController controller = controller(true);

        pairing(directory()).pair(partner.boxId(), new PairingController.PairRequest("site-b"));

        assertThat(transport.joined).containsExactly("simplex:/contact#b");
        peers.save(new Peer("site-b", 5, "Site B", NOW).boundTo(partner.boxId()));
        assertThat(controller.directory().boxes()).filteredOn(b -> b.boxId().equals(partner.boxId()))
                .extracting(DirectoryViews.BoxView::pairedAs).containsExactly("site-b");
        assertThatThrownBy(() -> pairing(directory()).pair(partner.boxId(), new PairingController.PairRequest("x")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("déjà appairée");
    }

    @Test
    void pairingRefusals() {
        assertThatThrownBy(() -> pairing(null).pair(partner.boxId(), new PairingController.PairRequest("b")))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> pairing(directory()).pair(UUID.randomUUID(), new PairingController.PairRequest("b")))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> pairing(directory()).pair(me.boxId(), new PairingController.PairRequest("b")))
                .hasMessageContaining("cette box");
        assertThatThrownBy(() -> pairing(directory()).pair(revoked.boxId(), new PairingController.PairRequest("b")))
                .hasMessageContaining("non active");
        assertThatThrownBy(() -> pairing(directory()).pair(silent.boxId(), new PairingController.PairRequest("b")))
                .hasMessageContaining("sans adresse");
        assertThatThrownBy(() -> pairing(directory()).pair(partner.boxId(), new PairingController.PairRequest("../x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(pairing(null).conflict(new IllegalStateException("x")).getStatus()).isEqualTo(409);
    }

    @Test
    void partnerOrganizationsTheirBoxesAndCollisionsAreShown() {
        LocalDirectory directory = directory();
        directory.federate(new com.imagunity.directory.RecognitionVerifier("chu-exemple", organization.publicKey(),
                SerialMemory.inMemory()), SerialMemory.inMemory());
        com.imagunity.directory.Organization partnerOrg = new com.imagunity.directory.Organization("bourgogne-fc",
                HybridKeyPair.generate());
        String relay = "https://relais.bourgogne-fc.example";
        com.imagunity.directory.Recognition.Partner p = new com.imagunity.directory.Recognition.Partner(
                partnerOrg.id(), partnerOrg.publicKey().encoded(), "https://annuaire.bourgogne-fc.example",
                List.of(relay));
        directory.synchronizeRecognitions(() -> List.of(organization.recognize(p,
                new com.imagunity.directory.Recognition.Scope(List.of("imagerie"), List.of("*")), NOW,
                Duration.ofDays(90))));
        UUID foreign = UUID.randomUUID();
        directory.synchronizePartner(p.fingerprint(), () -> List.of(
                partnerOrg.enroll(EnrollmentRequest.create(HybridKeyPair.generate(), foreign, "Site E",
                        Map.of("iu", relay + "/iu/v1/queues/e"), NOW), NOW, Duration.ofDays(30), 1),
                partnerOrg.enroll(EnrollmentRequest.create(HybridKeyPair.generate(), partner.boxId(), "Usurpatrice",
                        Map.of("iu", relay + "/iu/v1/queues/u"), NOW), NOW, Duration.ofDays(30), 1)));
        EnrollmentProgress progress = new EnrollmentProgress("chu-exemple", "F4KL", "https://annuaire", false);
        progress.failed(NOW, "annuaire injoignable");
        DirectoryController controller = new DirectoryController(Providers.of(BoxIdentity.class, me),
                Providers.of(LocalDirectory.class, directory), new BoxProperties("box-a"), clock, transport, peers,
                Providers.of(EnrollmentProgress.class, progress));

        DirectoryViews.DirectoryView view = controller.directory();
        assertThat(view.setup().organization()).isEqualTo("chu-exemple");
        assertThat(view.setup().directoryUrl()).isEqualTo("https://annuaire");
        assertThat(view.setup().error()).isEqualTo("annuaire injoignable");
        assertThat(view.setup().attemptAt()).isEqualTo(NOW);
        assertThat(view.setup().submittedAt()).isNull();
        assertThat(view.boxes()).extracting(DirectoryViews.BoxView::displayName).as("box locales d'abord")
                .containsExactly("Site A", "Site B", "Site C", "Site D", "Site E");
        DirectoryViews.BoxView e = view.boxes().getLast();
        assertThat(e.organization()).isEqualTo("bourgogne-fc");
        assertThat(e.refusal()).contains("pas dans les groupes autorisés");
        assertThat(view.boxes().getFirst().organization()).isNull();
        assertThat(view.boxes().getFirst().refusal()).isNull();
        assertThat(view.partners()).singleElement().satisfies(partnerView -> {
            assertThat(partnerView.organization()).isEqualTo("bourgogne-fc");
            assertThat(partnerView.shortCode()).isEqualTo(partnerOrg.publicKey().shortCode());
            assertThat(partnerView.status()).isEqualTo(BoxEntry.Status.ACTIVE);
            assertThat(partnerView.localGroups()).containsExactly("imagerie");
            assertThat(partnerView.relays()).containsExactly(relay);
            assertThat(partnerView.lastSync().accepted()).isEqualTo(1);
            assertThat(partnerView.boxes()).isEqualTo(1);
        });
        assertThat(view.collisions()).singleElement().satisfies(c -> {
            assertThat(c.boxId()).isEqualTo(partner.boxId());
            assertThat(c.claimant()).startsWith("bourgogne-fc (");
            assertThat(c.holder()).isEqualTo("cette organisation");
        });
        assertThatThrownBy(() -> pairing(directory).pair(foreign, new PairingController.PairRequest("site-e")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("pas dans les groupes autorisés");
        assertThat(controller(false).directory().partners()).isEmpty();
    }
}
