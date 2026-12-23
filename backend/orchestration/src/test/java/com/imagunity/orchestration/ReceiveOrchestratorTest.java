package com.imagunity.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.domain.exam.PacsBusyException;
import com.imagunity.domain.exam.PacsUnavailableException;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.inbound.InboundFile;
import com.imagunity.domain.inbound.InboundTransfer;
import com.imagunity.domain.peer.Peer;
import com.imagunity.packaging.PackagePart;
import com.imagunity.packaging.PackageReader;
import com.imagunity.packaging.PackagingConfig;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReceiveOrchestratorTest {

    private static final String STUDY = "2.25.77";
    private static final PeerId SENDER = new PeerId(9);

    @TempDir
    Path dir;

    private Instant now = Instant.parse("2026-11-11T12:00:00Z");
    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    };
    private final InMemoryRepositories.Inbound inbound = new InMemoryRepositories.Inbound();
    private final InMemoryRepositories.Peers peers = new InMemoryRepositories.Peers();
    private final FakeTransport transport = new FakeTransport();
    private final TransferMessages messages = new TransferMessages();
    private final List<List<StudyRestorer.Instance>> restored = new ArrayList<>();
    private final List<Path> restoredFilesSeen = new ArrayList<>();
    private IOException restoreFailure;
    /** Le PACS reçoit une autre étude, jusqu'à la fin de cette attente ; {@code null} : libre. */
    private CompletableFuture<Void> busyPacs;
    private int attempts;
    private boolean pacsAnswers;
    private ReceiveOrchestrator orchestrator;
    /** Fil des restitutions : aussitôt, ou retenu dans {@link #held} (PACS lent). */
    private final Executor restoring = this::onRestoringThread;
    private final Deque<Runnable> held = new ArrayDeque<>();
    private boolean slowPacs;
    private long nextFileId = 500;

    @BeforeEach
    void setUp() {
        peers.save(new Peer("box-a", SENDER.value(), "box-a", clock.instant()));
        orchestrator = orchestrator(1L << 30);
    }

    private ReceiveOrchestrator orchestrator(long maxFileSize) {
        StudyRestorer pacs = new StudyRestorer() {
            @Override
            public void restore(UUID origin, String study, List<Instance> instances) throws IOException {
                attempts++;
                if (busyPacs != null) {
                    throw new PacsBusyException("PACS_B", busyPacs);
                }
                if (restoreFailure != null) {
                    throw restoreFailure;
                }
                instances.forEach(i -> assertThat(i.file()).exists());
                restored.add(instances);
                instances.forEach(i -> restoredFilesSeen.add(i.file()));
            }

            @Override
            public boolean reachable(String name) {
                assertThat(name).isEqualTo("PACS_B");
                return pacsAnswers;
            }
        };
        return new ReceiveOrchestrator(inbound, peers, transport, new PackageReader(1L << 30), pacs,
                dir.resolve("inbox"), maxFileSize, Runnable::run, restoring, restoring, clock, PeerSecurity.none());
    }

    /** Paquets produits par un vrai empaqueteur, comme chez l'émetteur. */
    private List<PackagePart> packages(int series, long maxPartSize) throws IOException {
        return packages(series, maxPartSize, "sender-out");
    }

    private List<PackagePart> packages(int series, long maxPartSize, String out) throws IOException {
        List<ReceivedInstance> instances = new ArrayList<>();
        for (int s = 1; s <= series; s++) {
            Path seriesDir = Files.createDirectories(dir.resolve("sender/" + s));
            for (int i = 1; i <= 2; i++) {
                String sop = STUDY + "." + s + "." + i;
                Path file = Files.write(seriesDir.resolve(sop + ".dcm"), (sop + " données").getBytes());
                instances.add(new ReceivedInstance("1.2", sop, STUDY + "." + s, "1.2", file, Files.size(file)));
            }
        }
        ReceivedStudy study = new ReceivedStudy(STUDY, "IU_TO_B", "box-b", Set.of(), instances, clock.instant(),
                clock.instant());
        return new StudyPackager(new PackagingConfig(maxPartSize, 3)).pack(study, dir.resolve(out));
    }

    private TransferAnnouncement announcement(List<PackagePart> parts) {
        return new TransferAnnouncement(UUID.randomUUID(), parts.getFirst().manifest().packageGroupId(), STUDY,
                parts.stream().map(p -> new TransferAnnouncement.Part(p.index(), p.count(),
                        p.file().getFileName().toString(), p.size(), p.sha256())).toList(), clock.instant());
    }

    /** La même annonce, émise de nouveau par l'émetteur (relance). */
    private static TransferAnnouncement reissued(TransferAnnouncement a) {
        return new TransferAnnouncement(a.transferId(), a.packageGroupId(), a.studyInstanceUid(), a.parts(),
                a.announcedAt().plusSeconds(60));
    }

    /** Le partenaire propose le fichier ; renvoie son identifiant. */
    private long offer(PackagePart part) {
        long fileId = nextFileId++;
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, fileId,
                part.file().getFileName().toString(), part.size()));
        return fileId;
    }

    /** Le transport a fini le téléchargement : le fichier est à l'emplacement demandé. */
    private void download(long fileId, PackagePart part) throws IOException {
        Path target = transport.downloads.get(fileId);
        Files.copy(part.file(), target);
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, fileId, target));
    }

    private void announce(TransferAnnouncement a) {
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(SENDER, messages.encode(a)));
    }

    private InboundTransfer onlyTransfer() {
        assertThat(inbound.transfers).hasSize(1);
        return inbound.transfers.values().iterator().next();
    }

    @Test
    void filesThenAnnouncementRestoreTheStudy() throws IOException {
        List<PackagePart> parts = packages(2, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        long fileId = offer(parts.getFirst());
        assertThat(transport.downloads.get(fileId)).startsWithRaw(dir.resolve("inbox").resolve("box-a"));
        download(fileId, parts.getFirst());
        assertThat(restored).isEmpty();

        announce(announcement(parts));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(restored).singleElement().satisfies(instances -> {
            assertThat(instances).hasSize(4);
            assertThat(instances).extracting(StudyRestorer.Instance::sopInstanceUid)
                    .containsExactlyInAnyOrder(STUDY + ".1.1", STUDY + ".1.2", STUDY + ".2.1", STUDY + ".2.2");
        });
        assertThat(inbound.files.get(fileId).state()).isEqualTo(InboundFile.State.CONSUMED);
        assertThat(transport.downloads.get(fileId)).as("paquet supprimé").doesNotExist();
        assertThat(restoredFilesSeen).allSatisfy(f -> assertThat(f).as("dossier de travail supprimé").doesNotExist());
    }

    @Test
    void announcementThenFilesRestoreTheStudy() throws IOException {
        List<PackagePart> parts = packages(2, 60); // une série par paquet
        assertThat(parts).hasSize(2);
        announce(announcement(parts));
        long first = offer(parts.get(0));
        long second = offer(parts.get(1));

        download(second, parts.get(1));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        assertThat(onlyTransfer().restoredParts()).as("paquet 2 restitué sans attendre le 1").containsExactly(2);
        assertThat(onlyTransfer().restoredParts()).containsExactly(2);
        assertThat(restored).hasSize(1);
        download(first, parts.get(0));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(onlyTransfer().restoredParts()).containsExactly(2, 1);
        assertThat(onlyTransfer().restoredInstances()).isEqualTo(4);
        assertThat(restored).hasSize(2).allSatisfy(call -> assertThat(call).hasSize(2));
    }

    @Test
    void leftoversOfAnInterruptedRestoreDoNotFailTheTransfer() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        long fileId = offer(parts.getFirst());
        // Box arrêtée pendant le dépaquetage du paquet : des fichiers déjà extraits restent dans le dossier de travail.
        Path work = dir.resolve("inbox/box-a/restore-" + a.transferId() + "-1");
        Files.write(Files.createDirectories(work.resolve("paquet/" + STUDY + ".1")).resolve(STUDY + ".1.1.dcm"),
                "à moitié écrit".getBytes());
        Files.createDirectories(work.resolve("clair"));

        download(fileId, parts.getFirst());

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(restored).singleElement().satisfies(instances -> assertThat(instances).hasSize(2));
        assertThat(work).doesNotExist();
    }

    @Test
    void unpairedSenderIsIgnored() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        PeerId stranger = new PeerId(66);

        orchestrator.onTransportEvent(new TransportEvent.FileOffered(stranger, 1, part.file().getFileName().toString(),
                part.size()));
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(stranger,
                messages.encode(announcement(List.of(part)))));

        assertThat(transport.downloads).isEmpty();
        assertThat(inbound.transfers).isEmpty();
    }

    @Test
    void nonConformingFilesAreNotDownloaded() throws IOException {
        orchestrator = orchestrator(1000);
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        String name = part.file().getFileName().toString();

        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 1, "../../evil.tar.zst", 10));
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 2, "photo.jpg", 10));
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 3, name, 1001));
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 4, name, 0));

        assertThat(transport.downloads).isEmpty();
        assertThat(inbound.files).isEmpty();
    }

    @Test
    void aReplayedOfferResumesTheDownloadAndIsIgnoredOnceReceived() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        String name = part.file().getFileName().toString();

        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 1, name, part.size()));
        Path target = transport.downloads.get(1L);
        transport.downloads.clear();
        // Offre rejouée au redémarrage (arrêt avant le lancement du téléchargement) : relancé, même emplacement.
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 1, name, part.size()));
        assertThat(transport.downloads).containsExactly(Map.entry(1L, target));
        assertThat(inbound.files).hasSize(1);

        transport.downloads.clear();
        Files.copy(part.file(), target);
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, 1, target));
        orchestrator.onTransportEvent(new TransportEvent.FileOffered(SENDER, 1, name, part.size()));
        assertThat(transport.downloads).as("déjà reçu : rien à relancer").isEmpty();
    }

    @Test
    void aRestoredPacketLeftOnDiskIsRemovedAtTheNextExamination() throws IOException {
        List<PackagePart> parts = packages(2, 60); // deux paquets
        TransferAnnouncement a = announcement(parts);
        announce(a);
        long first = offer(parts.get(0));
        download(first, parts.get(0)); // paquet 1 restitué
        // Arrêt juste après la restitution : la copie du paquet 1 est restée « reçue » sur le disque.
        InboundFile consumed = inbound.files.get(first);
        Files.copy(parts.get(0).file(), consumed.file(), StandardCopyOption.REPLACE_EXISTING);
        inbound.saveFile(consumed.with(InboundFile.State.DOWNLOADED, clock.instant()));

        download(offer(parts.get(1)), parts.get(1));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(inbound.files.get(first).state()).isEqualTo(InboundFile.State.CONSUMED);
        assertThat(consumed.file()).as("copie supprimée").doesNotExist();
    }

    @Test
    void downloadRefusedByTransportFailsTheAnnouncedTransfer() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        transport.failReceive = true;

        long fileId = offer(parts.getFirst());

        assertThat(inbound.files.get(fileId).state()).isEqualTo(InboundFile.State.FAILED);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().errorMessage()).startsWith("Téléchargement impossible");
    }

    @Test
    void diskFailureOfTheTransportFailsTheTransferAndTellsTheSender() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        transport.failOnDisk = true;
        transport.failReceive = true;

        long fileId = nextFileId;
        assertThatCode(() -> offer(parts.getFirst())).doesNotThrowAnyException();

        assertThat(inbound.files.get(fileId).state()).as("pas bloqué « en téléchargement »")
                .isEqualTo(InboundFile.State.FAILED);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.FAILED);
        assertThat(sentAck().reason()).startsWith("Téléchargement impossible").contains("contacts.json");
    }

    @Test
    void diskFailureOnAReplayedOfferFailsTheTransfer() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        long fileId = offer(parts.getFirst());
        transport.failOnDisk = true;
        transport.failReceive = true;

        nextFileId = fileId; // la même offre, rejouée au redémarrage
        assertThatCode(() -> offer(parts.getFirst())).doesNotThrowAnyException();

        assertThat(inbound.files.get(fileId).state()).isEqualTo(InboundFile.State.FAILED);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
    }

    @Test
    void transportFailureDuringDownloadFailsTheTransfer() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        long fileId = offer(parts.getFirst());

        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "réception : NETWORK"));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "doublon"));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(999, "inconnu"));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().errorMessage()).isEqualTo("Transport : réception : NETWORK");
    }

    @Test
    void aSecondCopyOfAPacketIsDeletedAndItsFailureDoesNotFailTheTransfer() throws IOException {
        List<PackagePart> parts = packages(2, 60); // deux paquets : le transfert reste ouvert après le premier
        announce(announcement(parts));
        // Le même paquet 1 proposé deux fois (émetteur redémarré entre l'envoi et son enregistrement).
        long first = offer(parts.get(0));
        long second = offer(parts.get(0));
        long other = offer(parts.get(1));

        download(first, parts.get(0));
        assertThat(onlyTransfer().restoredParts()).containsExactly(1);
        download(second, parts.get(0));
        assertThat(inbound.files.get(second).state()).isEqualTo(InboundFile.State.CONSUMED);
        assertThat(transport.downloads.get(second)).as("copie en double supprimée").doesNotExist();

        // Une copie du paquet 2 échoue, l'autre arrive : le transfert n'échoue pas.
        long otherCopy = offer(parts.get(1));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(other, "réception : NETWORK"));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        download(otherCopy, parts.get(1));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(restored).hasSize(2);
    }

    @Test
    void fileFailureBeforeAnnouncementOnlyMarksTheFile() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        long fileId = offer(part);

        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "x"));

        assertThat(inbound.files.get(fileId).state()).isEqualTo(InboundFile.State.FAILED);
        assertThat(inbound.transfers).isEmpty();
    }

    @Test
    void packageDifferentFromAnnouncementIsRefused() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        TransferAnnouncement.Part p = a.parts().getFirst();
        TransferAnnouncement forged = new TransferAnnouncement(a.transferId(), a.packageGroupId(), STUDY,
                List.of(new TransferAnnouncement.Part(1, 1, p.fileName(), p.size(), "0".repeat(64))));
        long fileId = offer(parts.getFirst());
        download(fileId, parts.getFirst());

        announce(forged);

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().errorMessage()).contains("Empreinte du paquet 1/1");
        assertThat(restored).isEmpty();
    }

    @Test
    void manifestDifferentFromAnnouncementIsRefused() throws IOException {
        // Paquet renommé sous un autre groupe : nom, taille et empreinte cohérents avec l'annonce, mais pas le manifeste.
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        String otherGroup = UUID.randomUUID().toString();
        Path renamed = Files.copy(part.file(), part.file().resolveSibling(otherGroup + "-1-of-1.tar.zst"));
        PackagePart disguised = new PackagePart(renamed, part.manifest(), part.size(), part.sha256());
        TransferAnnouncement a = new TransferAnnouncement(UUID.randomUUID(), otherGroup, STUDY,
                List.of(new TransferAnnouncement.Part(1, 1, renamed.getFileName().toString(), part.size(), part.sha256())));
        download(offer(disguised), disguised);

        announce(a);

        assertThat(onlyTransfer().errorMessage()).contains("Manifeste du paquet 1");
    }

    @Test
    void incompleteStudyIsRefused() throws IOException {
        // Annonce d'un seul des deux paquets d'une étude : il manque des instances.
        List<PackagePart> parts = packages(2, 60);
        PackagePart first = parts.getFirst();
        String group = first.manifest().packageGroupId();
        Path single = Files.copy(first.file(), first.file().resolveSibling(group + "-1-of-1.tar.zst"));
        TransferAnnouncement a = new TransferAnnouncement(UUID.randomUUID(), group, STUDY,
                List.of(new TransferAnnouncement.Part(1, 1, single.getFileName().toString(), first.size(), first.sha256())));
        PackagePart offered = new PackagePart(single, first.manifest(), first.size(), first.sha256());
        download(offer(offered), offered);

        announce(a);

        assertThat(onlyTransfer().errorMessage()).contains("Manifeste du paquet 1");
    }

    @Test
    void pacsFailureFailsTheTransfer() throws IOException {
        restoreFailure = new IOException("PACS injoignable");
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());

        announce(announcement(parts));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().errorMessage()).isEqualTo("Restitution impossible : PACS injoignable");
        assertThat(dir.resolve("inbox/box-a")).isDirectoryNotContaining(p -> p.getFileName().toString().startsWith("restore-"));
    }

    @Test
    void invalidAnnouncementsAreIgnored() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement good = announcement(parts);
        TransferAnnouncement.Part p = good.parts().getFirst();
        String g = good.packageGroupId();
        List<TransferAnnouncement> invalid = List.of(
                new TransferAnnouncement(null, g, STUDY, good.parts()),
                new TransferAnnouncement(good.transferId(), null, STUDY, good.parts()),
                new TransferAnnouncement(good.transferId(), "pas-un-groupe", STUDY, good.parts()),
                new TransferAnnouncement(good.transferId(), g, "../x", good.parts()),
                new TransferAnnouncement(good.transferId(), g, STUDY, List.of()),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(1, 2, p.fileName(), p.size(), p.sha256()))),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(0, 1, p.fileName(), p.size(), p.sha256()))),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(1, 1, "autre.tar.zst", p.size(), p.sha256()))),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(1, 1, p.fileName(), 0, p.sha256()))),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(1, 1, p.fileName(), p.size(), null))),
                new TransferAnnouncement(good.transferId(), g, STUDY,
                        List.of(new TransferAnnouncement.Part(1, 1, p.fileName(), p.size(), "XYZ"))),
                new TransferAnnouncement(good.transferId(), g, STUDY, List.of(
                        new TransferAnnouncement.Part(1, 2, g + "-1-of-2.tar.zst", 1, p.sha256()),
                        new TransferAnnouncement.Part(1, 2, g + "-1-of-2.tar.zst", 1, p.sha256()))));

        invalid.forEach(this::announce);
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(SENDER, "bonjour"));

        assertThat(inbound.transfers).isEmpty();
        assertThat(good.problem()).isEmpty();
    }

    @Test
    void duplicateAnnouncementIsIgnored() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        download(offer(parts.getFirst()), parts.getFirst());
        announce(a);

        announce(a);

        assertThat(restored).hasSize(1);
        assertThat(transport.messages).as("une relecture ne renvoie pas d'accusé").hasSize(1);
    }

    @Test
    void replayedAnnouncementDoesNotReopenAFailedTransfer() throws IOException {
        restoreFailure = new IOException("PACS injoignable");
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        download(offer(parts.getFirst()), parts.getFirst());
        announce(a);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);

        announce(a); // rattrapage du transport après un redémarrage

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(transport.messages).hasSize(1);
    }

    @Test
    void unexpectedCompletionEventsAreIgnored() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        long fileId = offer(part);
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, 999, dir));
        orchestrator.onTransportEvent(new TransportEvent.FileSent(SENDER, fileId));
        orchestrator.onTransportEvent(new TransportEvent.PeerConnected(SENDER, "box-a"));

        Files.copy(part.file(), transport.downloads.get(fileId));
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, fileId, null)); // chemin demandé
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, fileId, null)); // doublon

        assertThat(inbound.files.get(fileId).state()).isEqualTo(InboundFile.State.DOWNLOADED);
        assertThat(inbound.files.get(fileId).file()).isEqualTo(transport.downloads.get(fileId));
    }

    @Test
    void recoveryRestoresAnnouncedTransfersWhosePackagesArrived() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        Path inboxFile = Files.createDirectories(dir.resolve("inbox/box-a")).resolve("7-" + a.parts().getFirst().fileName());
        Files.copy(parts.getFirst().file(), inboxFile);
        inbound.saveFile(new InboundFile(7, "box-a", a.parts().getFirst().fileName(), parts.getFirst().size(),
                InboundFile.State.DOWNLOADED, inboxFile, clock.instant()));
        inbound.saveTransfer(InboundTransfer.announced(a.transferId(), "box-a", a.packageGroupId(), STUDY, 1,
                messages.encode(a), clock.instant(), clock.instant()));

        orchestrator.recover();

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void recoveryWithNothingPending() {
        orchestrator.recover();

        assertThat(restored).isEmpty();
    }

    @Test
    void startSubscribesToTransportEvents() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        orchestrator.start();

        transport.emit(new TransportEvent.FileOffered(SENDER, 1, part.file().getFileName().toString(), part.size()));

        assertThat(transport.listeners).hasSize(1);
        assertThat(transport.downloads).containsKey(1L);
    }

    @Test
    void failingStepIsLoggedNotPropagated() {
        // Dépôt des partenaires absent : l'étape échoue, l'erreur est journalisée et rien n'est enregistré.
        ReceiveOrchestrator fragile = new ReceiveOrchestrator(inbound, null, transport, new PackageReader(1),
                (origin, s, i) -> { }, dir, 10, Runnable::run, Runnable::run, Runnable::run, clock,
                PeerSecurity.none());
        fragile.start();

        transport.emit(new TransportEvent.FileOffered(SENDER, 1, "x", 1));

        assertThat(inbound.files).isEmpty();
    }

    // --- Accusé de bout en bout ---

    private TransferAck sentAck() {
        assertThat(transport.messages).singleElement().satisfies(m -> assertThat(m.peer()).isEqualTo(SENDER));
        return messages.decodeAck(transport.messages.getFirst().text()).orElseThrow();
    }

    @Test
    void restorationIsAcknowledgedToTheSender() throws IOException {
        List<PackagePart> parts = packages(2, 60);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        assertThat(transport.messages).as("pas d'accusé avant la fin").isEmpty();
        download(offer(parts.get(0)), parts.get(0));
        download(offer(parts.get(1)), parts.get(1));

        TransferAck ack = sentAck();
        assertThat(ack.transferId()).isEqualTo(a.transferId());
        assertThat(ack.packageGroupId()).isEqualTo(a.packageGroupId());
        assertThat(ack.result()).isEqualTo(TransferAck.Result.RESTORED);
        assertThat(ack.instances()).isEqualTo(4);
        assertThat(ack.partsDigest()).isEqualTo(TransferMessages.partsDigest(a.packageGroupId(), a.parts()));
        assertThat(ack.reason()).isNull();
        assertThat(onlyTransfer().ackSent()).isTrue();
        assertThat(onlyTransfer().restoredInstances()).isEqualTo(4);
    }

    @Test
    void failureIsAcknowledgedWithItsReason() throws IOException {
        restoreFailure = new IOException("PACS injoignable");
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());

        announce(announcement(parts));

        TransferAck ack = sentAck();
        assertThat(ack.result()).isEqualTo(TransferAck.Result.FAILED);
        assertThat(ack.instances()).isZero();
        assertThat(ack.reason()).isEqualTo("Restitution impossible : PACS injoignable");
        assertThat(onlyTransfer().ackSent()).isTrue();
    }

    @Test
    void ackNotSentIsRetriedOnRecovery() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());
        transport.failSendMessage = true;

        announce(announcement(parts));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(onlyTransfer().ackSent()).isFalse();

        transport.failSendMessage = false;
        orchestrator.recover();

        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
        assertThat(onlyTransfer().ackSent()).isTrue();
        orchestrator.recover();
        assertThat(transport.messages).as("pas de second envoi").hasSize(1);
    }

    @Test
    void diskFailureOfAnAckDoesNotStopTheRecoveryOfTheOthers() throws IOException {
        for (int i = 0; i < 2; i++) {
            List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
            download(offer(parts.getFirst()), parts.getFirst());
            TransferAnnouncement a = announcement(parts);
            inbound.saveTransfer(InboundTransfer.announced(a.transferId(), "box-a", a.packageGroupId(), STUDY, 1,
                    messages.encode(a), clock.instant(), clock.instant()));
        }
        transport.failOnDisk = true;
        transport.failSendMessage = true;

        assertThatCode(orchestrator::recover).doesNotThrowAnyException();

        assertThat(inbound.transfers.values()).hasSize(2).allSatisfy(t -> {
            assertThat(t.state()).isEqualTo(InboundTransfer.State.RESTORED);
            assertThat(t.ackSent()).as("accusé à renvoyer").isFalse();
        });

        transport.failSendMessage = false;
        orchestrator.recover();
        assertThat(inbound.transfers.values()).allSatisfy(t -> assertThat(t.ackSent()).isTrue());
    }

    @Test
    void ackIsNotSentToAPeerNoLongerPaired() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());
        TransferAnnouncement a = announcement(parts);
        inbound.saveTransfer(InboundTransfer.announced(a.transferId(), "box-disparue", a.packageGroupId(), STUDY, 1,
                messages.encode(a), clock.instant(), clock.instant())
                .failed("x", clock.instant()));

        orchestrator.recover();

        assertThat(transport.messages).isEmpty();
        assertThat(inbound.findAwaitingAck()).hasSize(1);
    }

    @Test
    void longReasonsAreTruncated() {
        assertThat(Reasons.truncate(null)).isNull();
        assertThat(Reasons.truncate("abc")).isEqualTo("abc");
        assertThat(Reasons.truncate("a".repeat(TransferAck.MAX_REASON + 3))).hasSize(TransferAck.MAX_REASON);
    }

    // --- Relance par l'émetteur ---

    @Test
    void failedTransferIsAttemptedAgainOnNewAnnouncement() throws IOException {
        restoreFailure = new IOException("PACS injoignable");
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        long first = offer(parts.getFirst());
        download(first, parts.getFirst());
        announce(a);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(inbound.files.get(first).state()).as("paquet écarté").isEqualTo(InboundFile.State.FAILED);
        assertThat(transport.downloads.get(first)).doesNotExist();

        restoreFailure = null;
        announce(reissued(a)); // l'annonce arrive avant les paquets renvoyés
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        download(offer(parts.getFirst()), parts.getFirst());

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(onlyTransfer().createdAt()).isEqualTo(clock.instant());
        assertThat(transport.messages).hasSize(2);
        assertThat(messages.decodeAck(transport.messages.getLast().text()).orElseThrow().result())
                .isEqualTo(TransferAck.Result.RESTORED);
    }

    @Test
    void retriedPacketsArrivingBeforeTheRetryAnnouncementAreKept() throws IOException {
        List<PackagePart> parts = packages(2, 60); // deux paquets
        TransferAnnouncement a = announcement(parts);
        announce(a);
        download(offer(parts.get(0)), parts.get(0)); // paquet 1 restitué
        restoreFailure = new IOException("PACS injoignable");
        download(offer(parts.get(1)), parts.get(1)); // paquet 2 en échec : transfert en échec
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().restoredParts()).containsExactly(1);

        restoreFailure = null;
        long again = offer(parts.get(0)); // relance : les paquets arrivent avant l'annonce
        download(again, parts.get(0));
        assertThat(inbound.files.get(again).state()).as("copie gardée pour la relance")
                .isEqualTo(InboundFile.State.DOWNLOADED);
        download(offer(parts.get(1)), parts.get(1));
        announce(reissued(a));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(messages.decodeAck(transport.messages.getLast().text()).orElseThrow().result())
                .isEqualTo(TransferAck.Result.RESTORED);
    }

    @Test
    void announcementOfRestoredTransferOnlyResendsTheAck() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        download(offer(parts.getFirst()), parts.getFirst());
        announce(a);
        transport.downloads.clear();

        long again = offer(parts.getFirst());
        announce(reissued(a));

        assertThat(transport.downloads).as("paquet non retéléchargé").isEmpty();
        assertThat(inbound.files).doesNotContainKey(again);
        assertThat(restored).hasSize(1);
        assertThat(transport.messages).hasSize(2)
                .allSatisfy(m -> assertThat(messages.decodeAck(m.text())).isPresent());
    }

    @Test
    void retryWithAnotherGroupIsIgnored() throws IOException {
        restoreFailure = new IOException("PACS injoignable");
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        download(offer(parts.getFirst()), parts.getFirst());
        announce(a);
        String other = UUID.randomUUID().toString();

        announce(new TransferAnnouncement(a.transferId(), other, STUDY, List.of(new TransferAnnouncement.Part(1, 1,
                other + "-1-of-1.tar.zst", 10, "a".repeat(64)))));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(onlyTransfer().packageGroupId()).isEqualTo(a.packageGroupId());
    }

    /** Orchestrateur abonné au transport, avec cette autorisation des partenaires. */
    private void startWith(PeerAuthorization authorization) {
        orchestrator = new ReceiveOrchestrator(inbound, peers, transport, new PackageReader(1L << 30),
                (origin, s, i) -> restored.add(i), dir.resolve("inbox"), 1L << 30, Runnable::run,
                Runnable::run, Runnable::run, clock,
                new PeerSecurity(authorization, null, PacketEncryption.none()));
        orchestrator.start();
    }

    @Test
    void refusedPartnerIsNeitherDownloadedNorAnnounced() throws IOException {
        startWith(new PeerAuthorization() {
            @Override
            public Optional<String> refusal(Peer peer) {
                return Optional.of("Box du partenaire « box-a » révoquée dans l'annuaire");
            }

            @Override
            public boolean refusalMayLift(Peer peer) {
                return false;
            }
        });
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);

        offer(parts.getFirst());
        announce(announcement(parts));

        assertThat(transport.downloads).isEmpty();
        assertThat(inbound.transfers).isEmpty();
    }

    @Test
    void whatATemporarilyRefusedPartnerSendsIsHandledOnceItIsAccepted() throws IOException {
        AtomicBoolean refused = new AtomicBoolean(true);
        startWith(peer -> refused.get() ? Optional.of("pas encore vérifié par l'annuaire") : Optional.empty());
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        PackagePart part = parts.getFirst();
        TransportEvent offer = new TransportEvent.FileOffered(SENDER, 500, part.file().getFileName().toString(),
                part.size());
        TransportEvent announcement = new TransportEvent.MessageReceived(SENDER,
                messages.encode(announcement(parts)));

        transport.emit(offer);
        transport.emit(announcement);

        assertThat(transport.handled).as("à remettre par le transport").hasSize(2)
                .allMatch(CompletableFuture::isCompletedExceptionally);
        assertThat(transport.downloads).isEmpty();
        assertThat(inbound.transfers).isEmpty();

        refused.set(false);
        transport.emit(announcement);
        transport.emit(offer);
        download(500, part);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void anUnreadableAnnouncementDoesNotStopTheRecoveryOfTheOthers() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        inbound.saveTransfer(InboundTransfer.announced(UUID.randomUUID(), "box-a", "abîmé", STUDY, 1, "illisible",
                clock.instant().minusSeconds(9), clock.instant()));
        inbound.saveTransfer(InboundTransfer.announced(UUID.randomUUID(), "box-a", "abîmé-2", STUDY, 1, "illisible",
                clock.instant().minusSeconds(9), clock.instant()).failed("PACS injoignable", clock.instant()));
        download(offer(parts.getFirst()), parts.getFirst());
        TransferAnnouncement a = announcement(parts);
        inbound.saveTransfer(InboundTransfer.announced(a.transferId(), "box-a", a.packageGroupId(), STUDY, 1,
                messages.store(a), clock.instant(), clock.instant()));

        orchestrator.recover();

        assertThat(restored).hasSize(1);
        assertThat(inbound.findTransfer("box-a", a.transferId()).orElseThrow().ackSent()).isTrue();
    }

    @Test
    void theAckCarriesTheDateOfTheLastAnnouncement() throws IOException {
        List<PackagePart> parts = packages(2, 60); // deux paquets
        TransferAnnouncement a = announcement(parts);
        announce(a);
        download(offer(parts.get(0)), parts.get(0));
        TransferAnnouncement retried = reissued(a);

        announce(retried); // relancé par l'émetteur pendant la réception
        announce(a); // première annonce, remise en retard
        assertThat(onlyTransfer().restoredParts()).as("le paquet restitué reste acquis").containsExactly(1);
        restoreFailure = new IOException("PACS injoignable");
        download(offer(parts.get(1)), parts.get(1));

        TransferAck ack = messages.decodeAck(transport.messages.getLast().text()).orElseThrow();
        assertThat(ack.result()).isEqualTo(TransferAck.Result.FAILED);
        assertThat(ack.announcedAt()).isEqualTo(retried.announcedAt());
    }

    @Test
    void aRestoredPacketIsDeletedOnlyOnceTheDatabaseIsOnDisk() throws IOException {
        PackagePart part = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE).getFirst();
        announce(announcement(List.of(part)));
        long fileId = offer(part);
        List<List<Integer>> restoredParts = new ArrayList<>();
        inbound.onSync = () -> {
            assertThat(transport.downloads.get(fileId)).exists();
            restoredParts.add(onlyTransfer().restoredParts());
        };

        download(fileId, part);

        assertThat(restoredParts).as("forcée une fois la restitution enregistrée").containsExactly(List.of(1));
        assertThat(transport.downloads.get(fileId)).doesNotExist();
    }

    @Test
    void aRestoredPacketIsKeptWhenTheDatabaseCannotBeForcedToDisk() throws IOException {
        List<PackagePart> parts = packages(2, 1);
        announce(announcement(parts));
        long fileId = offer(parts.getFirst());
        inbound.onSync = () -> {
            throw new IllegalStateException("disque en panne");
        };

        download(fileId, parts.getFirst());

        assertThat(onlyTransfer().restoredParts()).as("la restitution continue").hasSize(1);
        assertThat(transport.downloads.get(fileId)).exists();

        inbound.onSync = () -> { };
        orchestrator.recover();
        assertThat(transport.downloads.get(fileId)).as("supprimé au démarrage suivant").doesNotExist();
        assertThat(restored).as("pas restitué deux fois").hasSize(1);
    }

    @Test
    void anAnnouncementIsHandledOnlyOnceTheDatabaseIsOnDisk() throws IOException {
        TransferAnnouncement a = announcement(packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE));
        inbound.onSync = () -> {
            assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
            throw new IllegalStateException("disque en panne");
        };

        assertThatThrownBy(() -> announce(a)).as("le transport garde l'annonce").hasMessage("disque en panne");

        List<UUID> onDisk = new ArrayList<>();
        inbound.onSync = () -> onDisk.add(onlyTransfer().transferId());
        announce(a); // remise de nouveau par le transport
        assertThat(onDisk).containsExactly(a.transferId());
    }

    // --- Événement remis après une panne de la base ---

    @Test
    void anArrivalInterruptedAfterTheFileWasSavedIsFinishedWhenItIsSignalledAgain() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        long fileId = offer(parts.getFirst());
        inbound.failTransferSave = 1;

        download(fileId, parts.getFirst());
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        orchestrator.onTransportEvent(new TransportEvent.FileReceived(SENDER, fileId, transport.downloads.get(fileId)));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
    }

    @Test
    void anAnnouncementInterruptedAfterItWasSavedIsFinishedWhenItIsDeliveredAgain() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());
        TransferAnnouncement a = announcement(parts);
        inbound.failTransferSave = 2; // l'annonce est enregistrée, pas la restitution

        announce(a);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        announce(a);

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
    }

    @Test
    void anAckThatCouldNotLeaveIsSentAgainWithoutARestart() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());
        transport.failSendMessage = true; // par exemple : annuaire pas à jour, partenaire refusé pour l'instant
        announce(announcement(parts));
        orchestrator.resumePending();
        assertThat(onlyTransfer().ackSent()).isFalse();

        transport.failSendMessage = false;
        orchestrator.resumePending();
        orchestrator.resumePending();

        assertThat(onlyTransfer().ackSent()).isTrue();
        assertThat(transport.messages).as("envoyé une fois").hasSize(1);
    }

    // --- PACS lent : la restitution se fait à part ---

    private void onRestoringThread(Runnable task) {
        if (slowPacs) {
            held.add(task);
        } else {
            task.run();
        }
    }

    @Test
    void aSlowPacsDoesNotHoldTheOtherSteps() throws IOException {
        slowPacs = true;
        List<PackagePart> parts = packages(3, 60); // une série par paquet
        announce(announcement(parts));
        download(offer(parts.get(0)), parts.get(0));
        download(offer(parts.get(1)), parts.get(1)); // reçu pendant la restitution du premier
        long third = offer(parts.get(2));

        assertThat(transport.downloads).as("les fichiers suivants sont acceptés").containsKey(third);
        assertThat(held).as("un paquet à la fois").hasSize(1);
        orchestrator.resumePending();
        assertThat(held).as("pas de restitution en double").hasSize(1);

        held.remove().run();
        assertThat(onlyTransfer().restoredParts()).containsExactly(1);
        held.remove().run();
        download(third, parts.get(2));
        held.remove().run();

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(restored).hasSize(3);
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
    }

    @Test
    void aRestorationOvertakenByAFailureDoesNotCount() throws IOException {
        slowPacs = true;
        List<PackagePart> parts = packages(2, 60);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        download(offer(parts.get(0)), parts.get(0));
        long second = offer(parts.get(1));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(second, "morceaux perdus"));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);

        announce(reissued(a)); // relancé avant la fin de la restitution, dont le paquet a été supprimé
        held.remove().run();

        assertThat(onlyTransfer().state()).as("la nouvelle tentative continue")
                .isEqualTo(InboundTransfer.State.ANNOUNCED);
        slowPacs = false;
        for (PackagePart part : parts) {
            download(offer(part), part);
        }
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(restored).hasSize(2);
    }

    @Test
    void aRestorationThatEndsAfterTheTransferFailedChangesNothing() throws IOException {
        slowPacs = true;
        List<PackagePart> parts = packages(2, 60);
        announce(announcement(parts));
        download(offer(parts.get(0)), parts.get(0));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(offer(parts.get(1)), "morceaux perdus"));

        held.remove().run();

        assertThat(onlyTransfer().errorMessage()).contains("morceaux perdus");
        assertThat(sentAck().result()).as("un seul accusé").isEqualTo(TransferAck.Result.FAILED);
    }

    @Test
    void aResultThatCouldNotBeSavedIsResumedWithoutARestart() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        inbound.failTransferSave = 1;
        download(offer(parts.getFirst()), parts.getFirst());
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);

        orchestrator.resumePending();

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
    }

    // --- PACS arrêté : les paquets attendent son retour ---

    private void stopPacs() {
        restoreFailure = new PacsUnavailableException("PACS_B", "PACS_B injoignable", null);
        pacsAnswers = false;
    }

    private void startPacs() {
        restoreFailure = null;
        pacsAnswers = true;
    }

    /** Le temps passe, avec une reprise à la fin. */
    private void after(Duration delay) {
        now = now.plus(delay);
        orchestrator.resumePending();
    }

    @Test
    void theStudyIsRestoredWhenThePacsComesBack() throws IOException {
        List<PackagePart> parts = packages(2, 60);
        announce(announcement(parts));
        stopPacs();
        long first = offer(parts.get(0));
        download(first, parts.get(0));
        download(offer(parts.get(1)), parts.get(1));
        after(Duration.ofHours(10));

        Instant stopped = now.minus(Duration.ofHours(10));
        assertThat(orchestrator.pacsWait(onlyTransfer()))
                .contains(new PacsWait("PACS_B", stopped, stopped.plus(Duration.ofHours(24))));
        assertThat(onlyTransfer().state()).as("ni échec, ni accusé").isEqualTo(InboundTransfer.State.ANNOUNCED);
        assertThat(transport.messages).isEmpty();
        assertThat(transport.downloads.get(first)).as("paquet gardé").exists();
        assertThat(attempts).as("pas de dépaquetage tant que le PACS ne répond pas").isEqualTo(1);

        startPacs();
        after(Duration.ofMinutes(1));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(orchestrator.pacsWait(onlyTransfer())).isEmpty();
        assertThat(sentAck().result()).isEqualTo(TransferAck.Result.RESTORED);
        assertThat(transport.downloads.get(first)).doesNotExist();
    }

    @Test
    void aPacsStoppedTooLongFailsTheTransferWhichCanBeSentAgain() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        stopPacs();
        long fileId = offer(parts.getFirst());
        download(fileId, parts.getFirst());
        after(Duration.ofHours(24).minusSeconds(1));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        after(Duration.ofSeconds(1));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
        assertThat(sentAck().reason()).contains("PACS sans réponse depuis 24 h");
        assertThat(transport.downloads.get(fileId)).doesNotExist();

        startPacs();
        announce(reissued(a));
        download(offer(parts.getFirst()), parts.getFirst());
        assertThat(onlyTransfer().state()).as("relancé, sans attendre").isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void aPacsThatAnswersButLosesTheStudyIsRetriedLessAndLessOften() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        stopPacs();
        pacsAnswers = true;
        download(offer(parts.getFirst()), parts.getFirst());

        for (int minute = 0; minute < 60; minute++) {
            after(Duration.ofMinutes(1));
        }
        assertThat(attempts).as("à 0, 1, 2, 4, 8, 16 et 32 minutes").isEqualTo(7);
        after(Duration.ofHours(23));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);
    }

    @Test
    void aTransferThatFailsWhileWaitingForThePacsIsForgotten() throws IOException {
        List<PackagePart> parts = packages(2, 60);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        stopPacs();
        download(offer(parts.get(0)), parts.get(0));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(offer(parts.get(1)), "morceaux perdus"));
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.FAILED);

        startPacs();
        announce(reissued(a));
        for (PackagePart part : parts) {
            download(offer(part), part);
        }
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void aPacketReceivedAfterTheFailureIsRemovedIfTheTransferIsNotSentAgain() throws IOException {
        List<PackagePart> parts = packages(2, 60);
        announce(announcement(parts));
        long first = offer(parts.get(0));
        long second = offer(parts.get(1));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(first, "morceaux perdus"));
        after(Duration.ofDays(1));
        download(second, parts.get(1));
        Path packet = transport.downloads.get(second);

        after(Duration.ofDays(8).minusSeconds(1));
        assertThat(packet).as("une relance peut encore s'en servir").exists();
        after(Duration.ofHours(1));

        assertThat(packet).doesNotExist();
        assertThat(inbound.files.get(second).state()).isEqualTo(InboundFile.State.FAILED);
    }

    @Test
    void aPacketThatWaitsForItsAnnouncementOrItsPacsIsKept() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        long fileId = offer(parts.getFirst());
        download(fileId, parts.getFirst());

        after(Duration.ofDays(30));
        assertThat(transport.downloads.get(fileId)).as("pas encore annoncé").exists();

        stopPacs();
        announce(announcement(parts));
        after(Duration.ofHours(1));
        assertThat(transport.downloads.get(fileId)).as("attend le PACS").exists();
    }

    @Test
    void anExamThatMissedThePacsJustBeforeItsReturnLeavesAtTheNextAttempt() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        announce(announcement(parts));
        stopPacs();
        download(offer(parts.getFirst()), parts.getFirst());

        startPacs();
        after(Duration.ofSeconds(5));

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void packetsNeverAnnouncedAreRemovedOnceTheWholeGroupIsOld() throws IOException {
        List<PackagePart> parts = packages(2, 60);
        long first = offer(parts.get(0));
        download(first, parts.get(0));
        after(Duration.ofDays(20));
        long second = offer(parts.get(1));
        download(second, parts.get(1));

        after(Duration.ofDays(29));
        assertThat(transport.downloads.get(first)).as("la suite est arrivée il y a moins de 30 jours").exists();
        after(Duration.ofDays(1).plusHours(1));

        assertThat(transport.downloads.get(first)).doesNotExist();
        assertThat(transport.downloads.get(second)).doesNotExist();
        assertThat(inbound.files.get(second).state()).isEqualTo(InboundFile.State.FAILED);
    }

    @Test
    void anExamAnnouncedAfterItsPacketsWereRemovedCanBeSentAgain() throws IOException {
        List<PackagePart> parts = packages(1, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        download(offer(parts.getFirst()), parts.getFirst());
        after(Duration.ofDays(31));

        TransferAnnouncement a = announcement(parts);
        announce(a);
        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        announce(reissued(a));
        download(offer(parts.getFirst()), parts.getFirst());

        assertThat(onlyTransfer().state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void anOldReceptionIsPurgedWithItsPackets() throws IOException {
        List<PackagePart> parts = packages(2, PackagingConfig.DEFAULT_MAX_PART_SIZE);
        long fileId = offer(parts.getFirst());
        assertThat(transport.downloads.get(fileId)).startsWithRaw(dir.resolve("inbox").resolve("box-a"));
        download(fileId, parts.getFirst());
        assertThat(restored).isEmpty();

        announce(announcement(parts));
        assertThat(inbound.transfers.values()).extracting(InboundTransfer::state)
                .containsExactly(InboundTransfer.State.RESTORED);
        assertThat(orchestrator.purgeTransfers(clock.instant(), 10).join()).as("trop récent").isZero();
        assertThat(orchestrator.purgeFiles(clock.instant(), 10).join()).isZero();

        assertThat(orchestrator.purgeTransfers(clock.instant().plusSeconds(1), 10).join()).isEqualTo(1);
        assertThat(orchestrator.purgeFiles(clock.instant().plusSeconds(1), 10).join()).isPositive();

        assertThat(inbound.transfers).isEmpty();
        assertThat(inbound.files).isEmpty();
    }

    // --- PACS occupé par une autre étude : chacun son tour ---

    /** Reçoit un examen entier, en autant de paquets que de séries. */
    private UUID receive(int series, String out) throws IOException {
        List<PackagePart> parts = packages(series, 60, out);
        TransferAnnouncement a = announcement(parts);
        announce(a);
        for (PackagePart part : parts) {
            download(offer(part), part);
        }
        return a.transferId();
    }

    private void freePacs() {
        CompletableFuture<Void> other = busyPacs;
        busyPacs = null;
        other.complete(null);
    }

    private InboundTransfer transfer(UUID id) {
        return inbound.findTransfer("box-a", id).orElseThrow();
    }

    @Test
    void aBusyPacsIsNeitherAFailureNorAStoppedPacs() throws IOException {
        busyPacs = new CompletableFuture<>();
        UUID id = receive(1, "un");
        after(Duration.ofHours(30));
        assertThat(transfer(id).state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        assertThat(orchestrator.pacsWait(transfer(id))).isEmpty();
        assertThat(attempts).as("pas de dépaquetage en attendant").isEqualTo(1);

        freePacs();

        assertThat(transfer(id).state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(attempts).isEqualTo(2);
    }

    @Test
    void transfersWaitingForTheSamePacsTakeTurns() throws IOException {
        busyPacs = new CompletableFuture<>();
        UUID first = receive(2, "un");
        UUID second = receive(2, "deux");
        UUID third = receive(1, "trois");
        assertThat(attempts).isEqualTo(3);
        slowPacs = true;
        freePacs();

        assertThat(held).as("un seul appelé").hasSize(1);
        held.remove().run();
        assertThat(transfer(first).restoredParts()).containsExactly(1);
        assertThat(held).hasSize(1);
        held.remove().run();
        assertThat(transfer(second).restoredParts()).as("un paquet chacun").containsExactly(1);
        held.remove().run();
        assertThat(transfer(third).state()).as("terminé sans attendre un autre tour")
                .isEqualTo(InboundTransfer.State.RESTORED);
        while (!held.isEmpty()) {
            assertThat(held).hasSize(1);
            held.remove().run();
        }
        assertThat(transfer(first).state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(transfer(second).state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(attempts).as("chaque paquet dépaqueté une fois, sauf les trois premiers essais").isEqualTo(3 + 5);
    }

    @Test
    void aCalledTransferThatFindsThePacsTakenAgainKeepsItsTurn() throws IOException {
        busyPacs = new CompletableFuture<>();
        UUID first = receive(1, "un");
        UUID second = receive(1, "deux");
        slowPacs = true;
        freePacs();
        busyPacs = new CompletableFuture<>(); // pris entre-temps par une étude qui n'attendait pas
        held.remove().run();
        assertThat(held).as("aucun essai tant qu'il est pris").isEmpty();

        freePacs();
        held.remove().run();

        assertThat(transfer(first).state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(transfer(second).state()).isEqualTo(InboundTransfer.State.ANNOUNCED);
        held.remove().run();
        assertThat(transfer(second).state()).isEqualTo(InboundTransfer.State.RESTORED);
    }

    @Test
    void aTransferThatFailsWhileQueuedLeavesItsTurnToTheNext() throws IOException {
        busyPacs = new CompletableFuture<>();
        List<PackagePart> parts = packages(2, 60, "un");
        TransferAnnouncement a = announcement(parts);
        announce(a);
        download(offer(parts.get(0)), parts.get(0));
        UUID second = receive(1, "deux");
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(offer(parts.get(1)), "morceaux perdus"));
        assertThat(transfer(a.transferId()).state()).isEqualTo(InboundTransfer.State.FAILED);

        freePacs();

        assertThat(transfer(second).state()).isEqualTo(InboundTransfer.State.RESTORED);
        assertThat(transfer(a.transferId()).state()).isEqualTo(InboundTransfer.State.FAILED);
    }

    @Test
    void aPacsStoppedWhileOthersQueueMakesThemAllWaitForIt() throws IOException {
        busyPacs = new CompletableFuture<>();
        UUID first = receive(1, "un");
        UUID second = receive(1, "deux");
        stopPacs();
        freePacs();
        assertThat(orchestrator.pacsWait(transfer(first))).isPresent();
        assertThat(orchestrator.pacsWait(transfer(second))).isPresent();

        startPacs();
        after(Duration.ofMinutes(1));

        assertThat(inbound.transfers.values()).extracting(InboundTransfer::state)
                .containsOnly(InboundTransfer.State.RESTORED);
    }
}
