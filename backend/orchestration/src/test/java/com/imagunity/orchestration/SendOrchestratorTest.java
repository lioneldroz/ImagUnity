package com.imagunity.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.packaging.PackagingConfig;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SendOrchestratorTest {

    private static final String STUDY = "2.25.9";

    @TempDir
    Path dir;

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-11T12:00:00Z"), ZoneOffset.UTC);
    private final InMemoryRepositories.Transfers transfers = new InMemoryRepositories.Transfers();
    private final InMemoryRepositories.Peers peers = new InMemoryRepositories.Peers();
    private final FakeTransport transport = new FakeTransport();
    private final TransferMessages messages = new TransferMessages();
    private SendOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        peers.save(new Peer("box-b", 5, "box-b", clock.instant()));
        orchestrator = orchestrator(PackagingConfig.defaults());
    }

    private SendOrchestrator orchestrator(PackagingConfig config) {
        return new SendOrchestrator(transfers, peers, new StudyPackager(config), transport, dir.resolve("outbox"),
                Runnable::run, clock, PeerSecurity.none());
    }

    private ReceivedStudy study(String destination, int series, int perSeries) throws IOException {
        List<ReceivedInstance> instances = new ArrayList<>();
        for (int s = 1; s <= series; s++) {
            Path seriesDir = Files.createDirectories(dir.resolve("incoming/IU_TO_B/" + STUDY + "/" + STUDY + "." + s));
            for (int i = 1; i <= perSeries; i++) {
                String sop = STUDY + "." + s + "." + i;
                Path file = Files.write(seriesDir.resolve(sop + ".dcm"), new byte[1000 + i]);
                instances.add(new ReceivedInstance("1.2.840.10008.5.1.4.1.1.2", sop, STUDY + "." + s,
                        "1.2.840.10008.1.2.1", file, 1000 + i));
            }
        }
        return new ReceivedStudy(STUDY, "IU_TO_B", destination, Set.of("ORTHANC_A"), instances, clock.instant(),
                clock.instant());
    }

    private void uploadAll() {
        for (FakeTransport.SentFile f : List.copyOf(transport.files)) {
            orchestrator.onTransportEvent(new TransportEvent.FileSent(f.peer(), f.fileId()));
        }
    }

    @Test
    void nominalSendGoesFromReceptionToAnnouncement() throws IOException {
        ReceivedStudy study = study("box-b", 2, 2);

        orchestrator.handleStudy(study);

        Transfer packaged = transfers.only();
        assertThat(packaged.state()).as("annoncé dès les paquets confiés").isEqualTo(TransferState.ANNOUNCED);
        assertThat(packaged.partCount()).isEqualTo(1);
        assertThat(transport.files).singleElement().satisfies(f -> {
            assertThat(f.peer()).isEqualTo(new PeerId(5));
            assertThat(f.file()).exists().startsWith(dir.resolve("outbox").resolve(packaged.id().toString()));
        });
        assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).doesNotExist());
        assertThat(dir.resolve("incoming/IU_TO_B/" + STUDY)).as("dossiers vides supprimés").doesNotExist();

        uploadAll();

        Transfer announced = transfers.only();
        assertThat(announced.state()).as("le dépôt ne change pas l'état").isEqualTo(TransferState.ANNOUNCED);
        assertThat(transfers.parts(announced.id())).allSatisfy(p -> assertThat(p.uploaded()).isTrue());
        assertThat(transport.messages).singleElement().satisfies(m -> {
            assertThat(m.peer()).isEqualTo(new PeerId(5));
            TransferAnnouncement a = messages.decodeAnnouncement(m.text()).orElseThrow();
            assertThat(a.transferId()).isEqualTo(announced.id());
            assertThat(a.packageGroupId()).isEqualTo(announced.packageGroupId());
            assertThat(a.studyInstanceUid()).isEqualTo(STUDY);
            TransferPart part = transfers.parts(announced.id()).getFirst();
            assertThat(a.parts()).containsExactly(new TransferAnnouncement.Part(1, 1,
                    part.file().getFileName().toString(), part.size(), part.sha256()));
        });
    }

    @Test
    void multiPartTransferIsAnnouncedOnceAllPartsAreHandedOver() throws IOException {
        orchestrator = orchestrator(new PackagingConfig(2500, 3)); // une série par paquet
        orchestrator.handleStudy(study("box-b", 2, 2));
        assertThat(transport.files).hasSize(2);
        assertThat(transfers.only().state()).as("annoncé avant le dépôt").isEqualTo(TransferState.ANNOUNCED);
        assertThat(messages.decodeAnnouncement(transport.messages.getFirst().text()).orElseThrow().parts())
                .extracting(TransferAnnouncement.Part::index).containsExactly(1, 2);

        FakeTransport.SentFile first = transport.files.getFirst();
        orchestrator.onTransportEvent(new TransportEvent.FileSent(first.peer(), first.fileId()));
        orchestrator.onTransportEvent(new TransportEvent.FileSent(first.peer(), first.fileId())); // doublon
        assertThat(transfers.parts(transfers.only().id())).extracting(TransferPart::uploaded)
                .containsExactly(true, false);
        assertThat(transport.messages).as("une seule annonce").hasSize(1);
    }

    @Test
    void unpairedDestinationFails() throws IOException {
        orchestrator.handleStudy(study("box-z", 1, 1));

        Transfer transfer = transfers.only();
        assertThat(transfer.state()).isEqualTo(TransferState.FAILED);
        assertThat(transfer.errorMessage()).contains("non appairé").contains("box-z");
        assertThat(transport.files).isEmpty();
    }

    @Test
    void packagingFailureFails() throws IOException {
        ReceivedStudy study = study("box-b", 1, 1);
        Files.delete(study.instances().getFirst().file());

        orchestrator.handleStudy(study);

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).startsWith("Empaquetage impossible");
    }

    @Test
    void transportFailureWhileHandingOverFails() throws IOException {
        transport.failSendFile = true;

        orchestrator.handleStudy(study("box-b", 1, 1));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).contains("paquet 1/1").contains("relais");
    }

    @Test
    void diskFailureOfTheTransportFailsTheTransferWhichCanBeRetried() throws IOException {
        transport.failOnDisk = true;
        transport.failSendFile = true;

        assertThat(orchestrator.submit(study("box-b", 1, 1))).as("étude prise en charge").isCompleted();

        Transfer failed = transfers.only();
        assertThat(failed.state()).as("visible en échec, pas bloqué « empaqueté »").isEqualTo(TransferState.FAILED);
        assertThat(failed.errorMessage()).contains("paquet 1/1").contains("contacts.json");

        transport.failSendFile = false;
        assertThat(orchestrator.retry(failed.id(), null)).isCompleted();
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void diskFailureOfTheTransportWhileAnnouncingFailsTheTransfer() throws IOException {
        transport.failOnDisk = true;
        transport.failSendMessage = true;

        orchestrator.submit(study("box-b", 1, 1));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).startsWith("Annonce impossible").contains("contacts.json");
    }

    @Test
    void announcementFailureFails() throws IOException {
        transport.failSendMessage = true;
        orchestrator.handleStudy(study("box-b", 1, 1));

        uploadAll();

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).startsWith("Annonce impossible");
    }

    @Test
    void transportReportedFailureFails() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        long fileId = transport.files.getFirst().fileId();

        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "envoi : quota"));
        Transfer failed = transfers.only();
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "autre")); // déjà en échec : ignoré

        assertThat(failed.state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).isEqualTo("Transport : envoi : quota");
    }

    @Test
    void eventsForUnknownFilesOrOtherComponentsAreIgnored() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));

        orchestrator.onTransportEvent(new TransportEvent.FileSent(new PeerId(5), 999));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(999, "x"));
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(new PeerId(5), "bonjour"));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void uploadEventAfterFailureDoesNotRevive() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        FakeTransport.SentFile f = transport.files.getFirst();
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(f.fileId(), "x"));

        orchestrator.onTransportEvent(new TransportEvent.FileSent(f.peer(), f.fileId()));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transport.messages).as("seulement l'annonce d'avant l'échec").hasSize(1);
    }

    @Test
    void studySignalledAgainWhileReceivedResumesTheSameTransfer() throws IOException {
        ReceivedStudy study = study("box-b", 1, 1);
        Transfer pending = Transfer.received(STUDY, "IU_TO_B", "box-b", 1001, clock.instant());
        transfers.create(pending);

        orchestrator.handleStudy(study);

        assertThat(transfers.only().id()).isEqualTo(pending.id());
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void instancesRecordedForATransferStillReceivedAreSentNotDeleted() throws IOException {
        // Arrêt de la box entre l'enregistrement des instances et le passage à PACKAGED.
        ReceivedStudy study = study("box-b", 1, 1);
        Transfer pending = Transfer.received(STUDY, "IU_TO_B", "box-b", 1001, clock.instant());
        transfers.create(pending);
        transfers.saveInstances(pending.id(), Map.of(study.instances().getFirst().sopInstanceUid(), "a".repeat(64)));

        orchestrator.handleStudy(study);

        assertThat(transfers.only().id()).isEqualTo(pending.id());
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transport.files).hasSize(1);
    }

    @Test
    void longFailureReasonsAreBounded() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        long fileId = transport.files.getFirst().fileId();

        orchestrator.onTransportEvent(new TransportEvent.FileFailed(fileId, "x".repeat(5000))); // texte du relais

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).hasSizeLessThanOrEqualTo(TransferAck.MAX_REASON);
    }

    @Test
    void studySignalledAgainAfterPackagingOnlyCleansUp() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        ReceivedStudy leftover = study("box-b", 1, 1); // fichiers revenus (suppression ratée, par exemple)

        orchestrator.handleStudy(leftover);

        assertThat(transfers.transfers).hasSize(1);
        assertThat(transport.files).hasSize(1);
        assertThat(leftover.instances()).allSatisfy(i -> assertThat(i.file()).doesNotExist());
    }

    @Test
    void seriesArrivingAfterPackagingLeaveInANewTransfer() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 2));
        Transfer first = transfers.only();
        assertThat(transfers.instances(first.id()).keySet()).containsExactlyInAnyOrder(STUDY + ".1.1", STUDY + ".1.2");

        // Le PACS envoie ensuite une seconde série, après l'empaquetage ; une instance de la première est revenue.
        ReceivedStudy later = study("box-b", 2, 2);
        List<ReceivedInstance> lateOnly = later.instances().stream()
                .filter(i -> i.seriesInstanceUid().equals(STUDY + ".2") || i.sopInstanceUid().equals(STUDY + ".1.1"))
                .toList();
        later.instances().stream().filter(i -> !lateOnly.contains(i)).forEach(i -> i.file().toFile().delete());
        orchestrator.handleStudy(new ReceivedStudy(STUDY, "IU_TO_B", "box-b", Set.of("ORTHANC_A"), lateOnly,
                clock.instant(), clock.instant()));

        assertThat(transfers.transfers).hasSize(2);
        Transfer second = transfers.transfers.values().stream().filter(t -> !t.id().equals(first.id()))
                .findFirst().orElseThrow();
        assertThat(second.state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transfers.instances(second.id()).keySet()).as("seule la série en retard repart")
                .containsExactlyInAnyOrder(STUDY + ".2.1", STUDY + ".2.2");
        assertThat(transport.files).hasSize(2);
        assertThat(lateOnly).allSatisfy(i -> assertThat(i.file()).doesNotExist());

        // Les mêmes instances signalées encore : rien de plus n'est envoyé.
        orchestrator.handleStudy(study("box-b", 2, 2));
        assertThat(transfers.transfers).hasSize(2);
        assertThat(transport.files).hasSize(2);
    }

    /** Étude dont le fichier de la première image a été supprimé depuis qu'elle a été signalée. */
    private ReceivedStudy withoutFirstFile(ReceivedStudy study) throws IOException {
        Files.delete(study.instances().getFirst().file());
        return study;
    }

    @Test
    void anInstanceTakenByAnEarlierTransferDoesNotBlockTheNewOnes() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        Transfer first = transfers.only();
        receive(BOX_B, ack(first, TransferAck.Result.RESTORED, null));
        assertThat(transfers.only().state()).isEqualTo(TransferState.ACKNOWLEDGED);

        ReceivedStudy again = withoutFirstFile(study("box-b", 1, 2));
        orchestrator.handleStudy(again);

        Transfer second = transfers.transfers.values().stream().filter(t -> !t.id().equals(first.id())).findFirst()
                .orElseThrow();
        assertThat(second.state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transfers.instances(second.id()).keySet()).as("la nouvelle image seule")
                .containsExactly(STUDY + ".1.2");
        assertThat(again.instances().getLast().file()).as("prise en charge").doesNotExist();
    }

    @Test
    void studyWhoseInstancesWereAllPackagedGivesNoTransfer() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        receive(BOX_B, ack(transfers.only(), TransferAck.Result.RESTORED, null));

        orchestrator.handleStudy(withoutFirstFile(study("box-b", 1, 1)));

        assertThat(transfers.only().state()).as("pas de transfert en échec").isEqualTo(TransferState.ACKNOWLEDGED);
    }

    @Test
    void aFileLostBeforePackagingStillFailsTheTransfer() throws IOException {
        orchestrator.handleStudy(withoutFirstFile(study("box-b", 1, 2)));

        assertThat(transfers.only().state()).as("jamais envoyée : perte signalée").isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).startsWith("Empaquetage impossible");
    }

    // --- Version corrigée d'une image, renvoyée par le PACS ---

    /** Orchestrateur dont l'horloge avance, pour ordonner les transferts. */
    private void useTickingClock() {
        AtomicLong seconds = new AtomicLong();
        Clock ticking = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return clock.instant().plusSeconds(seconds.incrementAndGet());
            }
        };
        orchestrator = new SendOrchestrator(transfers, peers, new StudyPackager(PackagingConfig.defaults()), transport,
                dir.resolve("outbox"), Runnable::run, ticking, PeerSecurity.none());
    }

    /** L'image 1 de la série 1, dans cette version. */
    private ReceivedStudy version(long version, String content) throws IOException {
        Path series = Files.createDirectories(dir.resolve("incoming/IU_TO_B/" + STUDY + "/" + STUDY + ".1"));
        String sop = STUDY + ".1.1";
        Path file = Files.writeString(series.resolve(ReceivedFiles.name(sop, version)), content);
        return new ReceivedStudy(STUDY, "IU_TO_B", "box-b", Set.of("ORTHANC_A"), List.of(new ReceivedInstance(
                "1.2.840.10008.5.1.4.1.1.2", sop, STUDY + ".1", "1.2.840.10008.1.2.1", file, content.length())),
                clock.instant(), clock.instant());
    }

    private static Path fileOf(ReceivedStudy study) {
        return study.instances().getFirst().file();
    }

    private Transfer last() {
        return transfers.findByStudy(STUDY, "IU_TO_B", "box-b").getFirst();
    }

    private static String sha256(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes()));
    }

    @Test
    void aCorrectedInstanceLeavesOnceTheCurrentTransferIsAcknowledged() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        Transfer first = transfers.only();
        ReceivedStudy corrected = version(2, "corrigée");

        orchestrator.handleStudy(corrected);

        assertThat(transfers.transfers).as("attend la fin du transfert en cours").hasSize(1);
        assertThat(fileOf(corrected)).as("gardée").exists();

        receive(BOX_B, ack(first, TransferAck.Result.RESTORED, null));

        assertThat(transfers.transfers).hasSize(2);
        assertThat(last().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transfers.instances(last().id())).containsOnly(Map.entry(STUDY + ".1.1", sha256("corrigée")));
        assertThat(fileOf(corrected)).doesNotExist();
    }

    @Test
    void anIdenticalInstanceSentAgainDuringTheTransferIsNotSentTwice() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        ReceivedStudy same = version(2, "originale");

        orchestrator.handleStudy(same);
        receive(BOX_B, ack(transfers.only(), TransferAck.Result.RESTORED, null));

        assertThat(transfers.transfers).hasSize(1);
        assertThat(fileOf(same)).doesNotExist();
    }

    @Test
    void onlyTheLastCorrectionIsSentAndNoneIfItRestoresTheVersionAlreadySent() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "v1"));
        Transfer first = transfers.only();
        ReceivedStudy second = version(2, "v2");
        orchestrator.handleStudy(second);
        ReceivedStudy third = version(3, "v3");
        orchestrator.handleStudy(third);
        assertThat(fileOf(second)).as("remplacée par la troisième").doesNotExist();
        assertThat(fileOf(third)).exists();

        orchestrator.handleStudy(version(4, "v1"));
        assertThat(fileOf(third)).as("retour à la version déjà envoyée").doesNotExist();
        receive(BOX_B, ack(first, TransferAck.Result.RESTORED, null));

        assertThat(transfers.transfers).hasSize(1);
    }

    @Test
    void anInstanceOfUnknownContentIsSentAgain() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        Transfer first = transfers.only();
        transfers.saveInstances(first.id(), Collections.singletonMap(STUDY + ".1.1", null)); // version antérieure

        orchestrator.handleStudy(version(2, "originale"));
        receive(BOX_B, ack(first, TransferAck.Result.RESTORED, null));

        assertThat(transfers.transfers).as("dans le doute, envoyée").hasSize(2);
    }

    @Test
    void aFailedTransferIsNotRetriedOverItsCorrection() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        Transfer first = transfers.only();
        orchestrator.handleStudy(version(2, "corrigée"));

        receive(BOX_B, ack(first, TransferAck.Result.FAILED, "PACS éteint"));

        Transfer correction = last();
        assertThat(correction.id()).as("la correction part").isNotEqualTo(first.id());
        assertThatThrownBy(() -> orchestrator.doRetry(first.id(), null)).isInstanceOf(RetryRefusedException.class)
                .hasMessageContaining("autre version");
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(transport.files.getLast().fileId(), "relais"));
        assertThat(orchestrator.doRetry(correction.id(), null).state()).as("la correction, elle, se relance")
                .isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void aFailedTransferSentAgainUnchangedCanStillBeRetried() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        Transfer first = transfers.only();
        receive(BOX_B, ack(first, TransferAck.Result.FAILED, "PACS éteint"));
        orchestrator.handleStudy(version(2, "originale"));

        assertThat(orchestrator.doRetry(first.id(), null).state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void anOlderVersionLeftOnDiskIsRemovedWhenANewerOneLeaves() throws Exception {
        ReceivedStudy old = version(1, "originale"); // reste d'un empaquetage en échec
        ReceivedStudy newer = version(3, "future");

        orchestrator.handleStudy(version(2, "corrigée"));

        assertThat(fileOf(old)).as("ne partira pas au prochain démarrage").doesNotExist();
        assertThat(fileOf(newer)).as("plus récente : gardée").exists();
    }

    @Test
    void aCorrectionStaysWaitingIfTheDatabaseFailsAtTheEndOfTheTransfer() throws Exception {
        useTickingClock();
        orchestrator.handleStudy(version(1, "originale"));
        Transfer first = transfers.only();
        ReceivedStudy corrected = version(2, "corrigée");
        orchestrator.handleStudy(corrected);
        transfers.failCreate = true;
        receive(BOX_B, ack(first, TransferAck.Result.RESTORED, null));
        assertThat(fileOf(corrected)).exists();
        assertThat(transfers.transfers).hasSize(1);

        transfers.failCreate = false;
        orchestrator.handleStudy(corrected); // redémarrage, ou étude signalée à nouveau
        assertThat(transfers.transfers).hasSize(2);
    }

    @Test
    void sameStudyRoutedToTwoPartnersGivesTwoTransfers() throws IOException {
        peers.save(new Peer("box-c", 6, "box-c", clock.instant()));

        orchestrator.handleStudy(study("box-b", 1, 1));
        orchestrator.handleStudy(study("box-c", 1, 1));

        assertThat(transfers.transfers.values()).extracting(Transfer::destination)
                .containsExactlyInAnyOrder("box-b", "box-c");
        assertThat(transfers.transfers.values()).allSatisfy(t -> assertThat(t.state()).isEqualTo(TransferState.ANNOUNCED));
        assertThat(transport.files).hasSize(2);
    }

    @Test
    void sharedDirectoriesAreKept() throws IOException {
        ReceivedStudy study = study("box-b", 1, 1);
        Path other = Files.writeString(study.instances().getFirst().file().resolveSibling("autre.dcm"), "x");

        orchestrator.handleStudy(study);

        assertThat(other).exists();
    }

    @Test
    void recoveryResumesInterruptedTransfers() throws IOException {
        // Transfert empaqueté dont un seul paquet avait été confié au transport avant l'arrêt.
        Transfer packaged = Transfer.received("2.25.1", "IU_TO_B", "box-b", 10, clock.instant()).packaged("g1", 2,
                clock.instant());
        transfers.create(packaged);
        Path p1 = Files.writeString(dir.resolve("p1.tar.zst"), "1");
        Path p2 = Files.writeString(dir.resolve("p2.tar.zst"), "2");
        transfers.saveParts(packaged.id(), List.of(
                new TransferPart(packaged.id(), 1, 2, p1, 1, "a".repeat(64), 7L, false),
                new TransferPart(packaged.id(), 2, 2, p2, 1, "b".repeat(64), null, false)));
        // Transfert déposé mais pas encore annoncé.
        Transfer uploaded = Transfer.received("2.25.2", "IU_TO_B", "box-b", 10, clock.instant()).packaged("g2", 1,
                clock.instant()).moveTo(TransferState.UPLOADED, clock.instant());
        transfers.create(uploaded);
        transfers.saveParts(uploaded.id(), List.of(new TransferPart(uploaded.id(), 1, 1, p1, 1, "c".repeat(64), 8L,
                true)));
        // Transfert reçu, en attente de l'entrée DICOM.
        transfers.create(Transfer.received("2.25.3", "IU_TO_B", "box-b", 10, clock.instant()));

        orchestrator.recover();

        assertThat(transport.files).singleElement().satisfies(f -> assertThat(f.file()).isEqualTo(p2));
        assertThat(transfers.find(uploaded.id()).orElseThrow().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transfers.find(packaged.id()).orElseThrow().state()).as("tous les paquets confiés : annoncé")
                .isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void diskFailureOfOneTransferDoesNotStopTheRecoveryOfTheOthers() throws IOException {
        Path packet = Files.writeString(dir.resolve("p.tar.zst"), "1");
        for (int i = 1; i <= 2; i++) {
            Transfer packaged = Transfer.received("2.25." + i, "IU_TO_B", "box-b", 10, clock.instant())
                    .packaged("g" + i, 1, clock.instant());
            transfers.create(packaged);
            transfers.saveParts(packaged.id(), List.of(new TransferPart(packaged.id(), 1, 1, packet, 1,
                    "a".repeat(64), null, false)));
        }
        transport.failOnDisk = true;
        transport.failSendFile = true;

        orchestrator.recover();

        assertThat(transfers.findByStates(Set.of(TransferState.FAILED))).as("aucun transfert oublié").hasSize(2);
    }

    @Test
    void recoveryCompletesTransferWhoseUploadsAllFinished() throws IOException {
        Transfer packaged = Transfer.received("2.25.1", "IU_TO_B", "box-b", 10, clock.instant()).packaged("g1", 1,
                clock.instant());
        transfers.create(packaged);
        transfers.saveParts(packaged.id(), List.of(new TransferPart(packaged.id(), 1, 1,
                Files.writeString(dir.resolve("p.tar.zst"), "1"), 1, "a".repeat(64), 7L, true)));

        orchestrator.recover();

        assertThat(transfers.find(packaged.id()).orElseThrow().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void recoveryWithNothingToDo() {
        orchestrator.recover();

        assertThat(transport.files).isEmpty();
    }

    @Test
    void announcementFailsWhenPeerWasRemoved() throws IOException {
        // Transfert déposé mais pas annoncé avant l'arrêt (version antérieure), dont le partenaire a disparu.
        Transfer uploaded = Transfer.received("2.25.2", "IU_TO_B", "box-b", 10, clock.instant()).packaged("g2", 1,
                clock.instant()).moveTo(TransferState.UPLOADED, clock.instant());
        transfers.create(uploaded);
        transfers.saveParts(uploaded.id(), List.of(new TransferPart(uploaded.id(), 1, 1,
                Files.writeString(dir.resolve("p.tar.zst"), "1"), 1, "c".repeat(64), 8L, true)));
        peers.peers.clear();

        orchestrator.recover();

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).contains("non appairé");
    }

    @Test
    void startSubscribesAndRecovers() throws IOException {
        orchestrator.start();
        orchestrator.submit(study("box-b", 1, 1));
        assertThat(transport.listeners).hasSize(1);

        FakeTransport.SentFile f = transport.files.getFirst();
        transport.emit(new TransportEvent.FileSent(f.peer(), f.fileId()));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void failingStepDoesNotStopTheOrchestrator() throws IOException {
        InMemoryRepositories.Transfers broken = new InMemoryRepositories.Transfers() {
            @Override
            public List<Transfer> findActive(String study, String calledAet, String destination) {
                throw new IllegalStateException("base indisponible");
            }
        };
        SendOrchestrator fragile = new SendOrchestrator(broken, peers, new StudyPackager(PackagingConfig.defaults()),
                transport, dir.resolve("outbox"), Runnable::run, clock, PeerSecurity.none());

        ReceivedStudy study = study("box-b", 1, 1);
        var handled = fragile.submit(study); // l'erreur n'est pas propagée, mais rendue à l'entrée DICOM

        assertThat(handled).as("étude à confier de nouveau").isCompletedExceptionally();
        assertThat(broken.transfers).isEmpty();
        assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).as("fichiers gardés").exists());
        assertThat(orchestrator.submit(study)).as("nouvel essai").isCompleted();
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    // --- Accusé de bout en bout ---

    private static final PeerId BOX_B = new PeerId(5);

    private Transfer announcedTransfer() throws IOException {
        orchestrator.handleStudy(study("box-b", 2, 2));
        uploadAll();
        Transfer transfer = transfers.only();
        assertThat(transfer.state()).isEqualTo(TransferState.ANNOUNCED);
        return transfer;
    }

    private TransferAck ack(Transfer transfer, TransferAck.Result result, String reason) {
        TransferAnnouncement a = messages.decodeAnnouncement(transport.messages.getLast().text()).orElseThrow();
        return new TransferAck(transfer.id(), transfer.packageGroupId(), result,
                result == TransferAck.Result.RESTORED ? 4 : 0,
                TransferMessages.partsDigest(a.packageGroupId(), a.parts()), reason);
    }

    private void receive(PeerId from, TransferAck ack) {
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(from, messages.encode(ack)));
    }

    private Path outboxOf(Transfer transfer) {
        return dir.resolve("outbox").resolve(transfer.id().toString());
    }

    @Test
    void restoredAckAcknowledgesTheTransferAndEmptiesItsOutbox() throws IOException {
        Transfer transfer = announcedTransfer();
        assertThat(outboxOf(transfer)).isNotEmptyDirectory();

        receive(BOX_B, ack(transfer, TransferAck.Result.RESTORED, null));

        Transfer acknowledged = transfers.only();
        assertThat(acknowledged.state()).isEqualTo(TransferState.ACKNOWLEDGED);
        assertThat(acknowledged.errorMessage()).isNull();
        assertThat(outboxOf(transfer)).doesNotExist();
        assertThat(dir.resolve("outbox")).as("les autres envois restent").exists();
        assertThat(transport.discarded).as("paquets retirés des relais")
                .containsExactlyElementsOf(transport.files.stream().map(FakeTransport.SentFile::fileId).toList());
    }

    @Test
    void relayCleanupFailureDoesNotBlockTheAcknowledgement() throws IOException {
        Transfer transfer = announcedTransfer();
        transport.failDiscard = true;

        receive(BOX_B, ack(transfer, TransferAck.Result.RESTORED, null));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ACKNOWLEDGED);
        assertThat(outboxOf(transfer)).doesNotExist();
    }

    @Test
    void diskFailureDuringRelayCleanupDoesNotBlockTheAcknowledgement() throws IOException {
        Transfer transfer = announcedTransfer();
        transport.failOnDisk = true;
        transport.failDiscard = true;

        receive(BOX_B, ack(transfer, TransferAck.Result.RESTORED, null));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ACKNOWLEDGED);
        assertThat(outboxOf(transfer)).doesNotExist();
    }

    @Test
    void failedAckFailsTheTransferAndKeepsItsPackages() throws IOException {
        Transfer transfer = announcedTransfer();

        receive(BOX_B, ack(transfer, TransferAck.Result.FAILED, "Restitution impossible :\nPACS injoignable"));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage())
                .isEqualTo("Échec chez le destinataire : Restitution impossible : PACS injoignable");
        assertThat(outboxOf(transfer)).isNotEmptyDirectory();
        assertThat(transport.discarded).as("le destinataire n'en a plus besoin ; une relance redépose").isNotEmpty();
    }

    @Test
    void ackWithOtherPackagesFailsTheTransfer() throws IOException {
        Transfer transfer = announcedTransfer();
        TransferAck good = ack(transfer, TransferAck.Result.RESTORED, null);

        receive(BOX_B, new TransferAck(good.transferId(), good.packageGroupId(), good.result(), 4, "0".repeat(64),
                null));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).startsWith("Accusé du destinataire incohérent");
        assertThat(outboxOf(transfer)).isNotEmptyDirectory();
        assertThat(transport.discarded).as("accusé douteux : rien n'est retiré").isEmpty();
    }

    @Test
    void ackWithOtherGroupFailsTheTransfer() throws IOException {
        Transfer transfer = announcedTransfer();
        TransferAck good = ack(transfer, TransferAck.Result.RESTORED, null);

        receive(BOX_B, new TransferAck(good.transferId(), "autre-groupe", good.result(), 4, good.partsDigest(), null));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
    }

    @Test
    void ackFromAnotherContactIsIgnored() throws IOException {
        Transfer transfer = announcedTransfer();
        peers.save(new Peer("box-c", 6, "box-c", clock.instant()));
        TransferAck ack = ack(transfer, TransferAck.Result.RESTORED, null);

        receive(new PeerId(66), ack); // non appairé
        receive(new PeerId(6), ack);  // appairé, mais pas destinataire de ce transfert

        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(outboxOf(transfer)).isNotEmptyDirectory();
    }

    @Test
    void ackForUnknownTransferIsIgnored() throws IOException {
        Transfer transfer = announcedTransfer();
        TransferAck ack = ack(transfer, TransferAck.Result.RESTORED, null);

        receive(BOX_B, new TransferAck(UUID.randomUUID(), ack.packageGroupId(), ack.result(), 4,
                ack.partsDigest(), null));
        receive(BOX_B, new TransferAck(null, ack.packageGroupId(), ack.result(), 4, ack.partsDigest(), null));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void ackOfFinishedTransferIsIgnored() throws IOException {
        Transfer transfer = announcedTransfer();
        TransferAck restored = ack(transfer, TransferAck.Result.RESTORED, null);
        receive(BOX_B, restored);

        receive(BOX_B, restored);
        receive(BOX_B, ack(transfer, TransferAck.Result.FAILED, "trop tard"));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ACKNOWLEDGED);
    }

    @Test
    void otherMessagesAreNotAcks() throws IOException {
        Transfer transfer = announcedTransfer();

        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(BOX_B, "bonjour"));
        orchestrator.onTransportEvent(new TransportEvent.MessageReceived(BOX_B, transport.messages.getLast().text()));

        assertThat(transfers.find(transfer.id()).orElseThrow().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void recoveryEmptiesTheOutboxOfAcknowledgedTransfers() throws IOException {
        Transfer leftover = announcedTransfer();
        transfers.update(leftover.moveTo(TransferState.ACKNOWLEDGED, clock.instant())); // arrêt avant le ménage
        Transfer clean = Transfer.received("2.25.10", "IU_TO_B", "box-b", 1, clock.instant());
        transfers.create(clean);
        transfers.update(clean.packaged("g", 1, clock.instant()).moveTo(TransferState.UPLOADED, clock.instant())
                .moveTo(TransferState.ANNOUNCED, clock.instant()).moveTo(TransferState.ACKNOWLEDGED, clock.instant()));

        orchestrator.recover();

        assertThat(outboxOf(leftover)).doesNotExist();
        assertThat(outboxOf(clean)).doesNotExist();
    }

    @Test
    void reasonFromPartnerIsSanitized() {
        assertThat(Reasons.clean(null)).isEqualTo("cause non précisée");
        assertThat(Reasons.clean("  ")).isEqualTo("cause non précisée");
        assertThat(Reasons.clean("a\u0007b\r\n")).isEqualTo("a b");
        assertThat(Reasons.clean("x".repeat(600))).hasSize(TransferAck.MAX_REASON);
    }

    // --- Relance ---

    private Transfer failedAtDestination() throws IOException {
        Transfer transfer = announcedTransfer();
        receive(BOX_B, ack(transfer, TransferAck.Result.FAILED, "PACS injoignable"));
        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        return transfer;
    }

    @Test
    void retryResendsThePackagesAndAnnouncesAgain() throws IOException {
        Transfer transfer = failedAtDestination();
        int sentBefore = transport.files.size();

        Transfer retried = orchestrator.retry(transfer.id(), null).join();

        assertThat(retried.state()).as("annoncé de nouveau dès les paquets confiés").isEqualTo(TransferState.ANNOUNCED);
        assertThat(retried.errorMessage()).isNull();
        assertThat(transport.files).hasSize(2 * sentBefore);
        uploadAll();
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transport.messages).hasSize(2);
        assertThat(messages.decodeAnnouncement(transport.messages.getLast().text()).orElseThrow().transferId())
                .isEqualTo(transfer.id());

        receive(BOX_B, ack(transfer, TransferAck.Result.RESTORED, null));
        assertThat(transfers.only().state()).isEqualTo(TransferState.ACKNOWLEDGED);
    }

    @Test
    void retryIsRefusedWhenNotPossible() throws IOException {
        assertThat(orchestrator.retry(UUID.randomUUID(), null))
                .failsWithin(Duration.ofSeconds(1)).withThrowableThat()
                .withCauseInstanceOf(NoSuchElementException.class);

        Transfer announced = announcedTransfer();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.doRetry(announced.id(), null))
                .isInstanceOf(RetryRefusedException.class).hasMessageContaining("annoncé")
                .hasMessageContaining("accusé en retard");

        Transfer early = Transfer.received("2.25.11", "IU_TO_B", "box-b", 1, clock.instant());
        transfers.create(early);
        transfers.update(early.failed("Empaquetage impossible", clock.instant()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.doRetry(early.id(), null))
                .isInstanceOf(RetryRefusedException.class).hasMessageContaining("avant l'empaquetage");
    }

    @Test
    void retryIsRefusedWhenAPackageIsGone() throws IOException {
        Transfer transfer = failedAtDestination();
        Files.delete(transfers.parts(transfer.id()).getFirst().file());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.doRetry(transfer.id(), null))
                .isInstanceOf(RetryRefusedException.class).hasMessageContaining("absent du dossier d'envoi");
        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
    }

    @Test
    void failedPackagingWithoutPartsCannotBeRetried() {
        Transfer packagedNoParts = Transfer.received("2.25.12", "IU_TO_B", "box-b", 1, clock.instant());
        transfers.create(packagedNoParts);
        transfers.update(packagedNoParts.packaged("g", 1, clock.instant()).failed("x", clock.instant()));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.doRetry(packagedNoParts.id(), null))
                .isInstanceOf(RetryRefusedException.class);
    }

    @Test
    void refusedPartnerFailsTheTransfer() throws IOException {
        orchestrator = new SendOrchestrator(transfers, peers, new StudyPackager(PackagingConfig.defaults()), transport,
                dir.resolve("outbox"), Runnable::run, clock,
                new PeerSecurity(peer -> Optional.of("Box du partenaire « box-b » révoquée dans l'annuaire"),
                        null, PacketEncryption.none()));

        orchestrator.handleStudy(study("box-b", 1, 1));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
        assertThat(transfers.only().errorMessage()).contains("révoquée");
        assertThat(transport.files).isEmpty();
    }

    // --- Écritures forcées avant les suppressions ---

    @Test
    void receivedInstancesAreDeletedOnlyOnceTheDatabaseIsOnDisk() throws IOException {
        ReceivedStudy study = study("box-b", 1, 2);
        List<TransferState> states = new ArrayList<>();
        transfers.onSync = () -> {
            assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).exists());
            states.add(transfers.only().state());
        };

        orchestrator.handleStudy(study);

        assertThat(states).as("forcée une fois l'empaquetage enregistré").containsExactly(TransferState.PACKAGED);
        assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).doesNotExist());
    }

    @Test
    void receivedInstancesAreKeptWhenTheDatabaseCannotBeForcedToDisk() throws IOException {
        ReceivedStudy study = study("box-b", 1, 2);
        transfers.onSync = () -> {
            throw new IllegalStateException("disque en panne");
        };

        orchestrator.handleStudy(study);

        assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).exists());
        assertThat(transfers.only().state()).as("l'envoi continue").isEqualTo(TransferState.ANNOUNCED);

        transfers.onSync = () -> { };
        orchestrator.handleStudy(study); // signalée de nouveau au démarrage suivant
        assertThat(study.instances()).allSatisfy(i -> assertThat(i.file()).doesNotExist());
        assertThat(transfers.only().state()).as("pas de second envoi").isEqualTo(TransferState.ANNOUNCED);
    }

    /** Accusé de la première annonce du transfert, relancé depuis. */
    private TransferAck ackOfFirstAttempt(TransferAck.Result result) throws IOException {
        useTickingClock();
        Transfer transfer = announcedTransfer();
        TransferAnnouncement first = messages.decodeAnnouncement(transport.messages.getLast().text()).orElseThrow();
        TransferAck ack = ack(transfer, result, result == TransferAck.Result.RESTORED ? null : "PACS arrêté");
        orchestrator.doRetry(transfer.id(), transfer.updatedAt().plusSeconds(1)); // accusé en retard : relancé
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
        return new TransferAck(ack.transferId(), ack.packageGroupId(), ack.result(), ack.instances(),
                ack.partsDigest(), ack.reason(), first.announcedAt());
    }

    @Test
    void lateFailureOfAPreviousAttemptDoesNotFailTheNewOne() throws IOException {
        receive(BOX_B, ackOfFirstAttempt(TransferAck.Result.FAILED));

        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
        assertThat(transport.discarded).as("les paquets de la nouvelle tentative restent").isEmpty();
    }

    @Test
    void lateRestorationOfAPreviousAttemptAcknowledgesTheTransfer() throws IOException {
        receive(BOX_B, ackOfFirstAttempt(TransferAck.Result.RESTORED));

        assertThat(transfers.only().state()).as("l'étude est arrivée").isEqualTo(TransferState.ACKNOWLEDGED);
    }

    @Test
    void failureOfTheCurrentAttemptFailsTheTransfer() throws IOException {
        TransferAck late = ackOfFirstAttempt(TransferAck.Result.FAILED);
        TransferAnnouncement second = messages.decodeAnnouncement(transport.messages.getLast().text()).orElseThrow();

        receive(BOX_B, new TransferAck(late.transferId(), late.packageGroupId(), late.result(), 0,
                late.partsDigest(), "PACS arrêté", second.announcedAt()));

        assertThat(transfers.only().state()).isEqualTo(TransferState.FAILED);
    }

    @Test
    void retryRemovesThePackagesOfTheFailedAttemptFromTheRelays() throws IOException {
        orchestrator = orchestrator(new PackagingConfig(2500, 3));
        orchestrator.handleStudy(study("box-b", 2, 2)); // deux paquets : 100 et 101
        orchestrator.onTransportEvent(new TransportEvent.FileSent(BOX_B, 100));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(101, "relais plein"));

        orchestrator.doRetry(transfers.only().id(), null);

        assertThat(transport.discarded).as("retirés avant le nouveau dépôt").containsExactly(100L, 101L);
        assertThat(transport.files).extracting(FakeTransport.SentFile::fileId).containsExactly(100L, 101L, 102L, 103L);
        assertThat(transfers.only().state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void relayCleanupFailureDoesNotPreventTheRetry() throws IOException {
        orchestrator.handleStudy(study("box-b", 1, 1));
        orchestrator.onTransportEvent(new TransportEvent.FileFailed(100, "relais injoignable"));
        transport.failDiscard = true;

        assertThat(orchestrator.doRetry(transfers.only().id(), null).state()).isEqualTo(TransferState.ANNOUNCED);
    }

    @Test
    void retryOfAnUnacknowledgedTransferLeavesItsPackagesToTheRecipient() throws IOException {
        useTickingClock();
        Transfer transfer = announcedTransfer();

        orchestrator.doRetry(transfer.id(), transfer.updatedAt().plusSeconds(1));

        assertThat(transport.discarded).as("le destinataire les télécharge peut-être encore").isEmpty();
    }

    @Test
    void anAckIsHandledOnlyOnceTheDatabaseIsOnDisk() throws IOException {
        Transfer transfer = announcedTransfer();
        List<TransferState> onDisk = new ArrayList<>();
        transfers.onSync = () -> onDisk.add(transfers.only().state());

        receive(BOX_B, ack(transfer, TransferAck.Result.RESTORED, null));

        assertThat(onDisk).containsExactly(TransferState.ACKNOWLEDGED);
    }

    @Test
    void anOldTransferIsPurgedWithThePacketsKeptForARetry() throws IOException {
        Transfer announced = announcedTransfer();
        assertThat(orchestrator.purge(clock.instant().plusSeconds(1), 10).join()).as("en cours").isZero();
        receive(BOX_B, ack(announced, TransferAck.Result.FAILED, "PACS plein"));
        assertThat(orchestrator.purge(clock.instant(), 10).join()).as("trop récent").isZero();
        assertThat(outboxOf(announced)).isNotEmptyDirectory();

        assertThat(orchestrator.purge(clock.instant().plusSeconds(1), 10).join()).isEqualTo(1);

        assertThat(transfers.transfers).isEmpty();
        assertThat(transfers.parts(announced.id())).isEmpty();
        assertThat(outboxOf(announced)).doesNotExist();
        assertThat(dir.resolve("outbox")).exists();
    }
}
