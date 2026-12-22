package com.imagunity.orchestration;

import com.imagunity.domain.exam.ReceivedFiles;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.storage.FileDigests;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.domain.transfer.TransferPart;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.domain.transfer.TransferState;
import com.imagunity.packaging.PackagePart;
import com.imagunity.packaging.StudyPackager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Prise en charge des études reçues du PACS : trie leurs instances (déjà envoyées, nouvelles, corrigées), puis les
 * empaquette dans un transfert.
 *
 * <p>Une instance renvoyée pendant un transfert qui la contient ne repart que si son contenu a changé, dans un nouveau
 * transfert, une fois celui en cours terminé ({@link #sendCorrections}).
 */
final class StudyIntake {

    private static final System.Logger LOG = System.getLogger(StudyIntake.class.getName());

    private final TransferRepository transfers;
    private final StudyPackager packager;
    private final Outbox outbox;
    private final Clock clock;
    private final Consumer<Runnable> later;
    private final Consumer<Transfer> handOver;
    private final BiConsumer<Transfer, String> failure;
    /**
     * Versions corrigées en attente de la fin du transfert en cours, par SOP Instance UID ; lues et modifiées par le
     * seul fil de l'orchestrateur. Leurs fichiers restent dans le dossier de réception : après un redémarrage, l'entrée
     * DICOM les signale à nouveau.
     */
    private final Map<StudyKey, Map<String, ReceivedInstance>> corrections = new HashMap<>();

    /** Étude, reçue sur cette destination DICOM, vers ce partenaire. */
    private record StudyKey(String studyInstanceUid, String calledAet, String destination) {

        static StudyKey of(ReceivedStudy study) {
            return new StudyKey(study.studyInstanceUid(), study.calledAet(), study.destination());
        }
    }

    /**
     * @param later    exécute une étape plus tard, sur le fil de l'orchestrateur
     * @param handOver envoie un transfert empaqueté
     * @param failure  met un transfert en échec, avec son motif
     */
    StudyIntake(TransferRepository transfers, StudyPackager packager, Outbox outbox, Clock clock,
                Consumer<Runnable> later, Consumer<Transfer> handOver, BiConsumer<Transfer, String> failure) {
        this.transfers = transfers;
        this.packager = packager;
        this.outbox = outbox;
        this.clock = clock;
        this.later = later;
        this.handOver = handOver;
        this.failure = failure;
    }

    /** Trie les instances reçues, puis empaquette celles à envoyer dans un transfert, confié ensuite à l'envoi. */
    void handle(ReceivedStudy received) {
        List<Transfer> active = transfers.findActive(received.studyInstanceUid(), received.calledAet(),
                received.destination());
        ReceivedStudy study = withInstances(received, mergeWithWaiting(received));
        Map<String, String> packaged = packagedVersions(active);
        // Déjà empaquetées, contenu identique : restes de réception (arrêt de la box juste après l'empaquetage) ou
        // image renvoyée par le PACS, à supprimer. Contenu différent : version corrigée, gardée jusqu'à la fin du
        // transfert en cours, pour que l'ancienne version n'arrive pas après elle. Les autres, par exemple une série
        // arrivée après l'empaquetage de l'étude, partent aussitôt : rien n'est supprimé sans avoir été envoyé.
        List<ReceivedInstance> identical = new ArrayList<>();
        List<ReceivedInstance> corrected = new ArrayList<>();
        List<ReceivedInstance> fresh = new ArrayList<>();
        for (ReceivedInstance instance : study.instances()) {
            if (!packaged.containsKey(instance.sopInstanceUid())) {
                fresh.add(instance);
            } else if (sameContent(instance, packaged.get(instance.sopInstanceUid()))) {
                identical.add(instance);
            } else {
                corrected.add(instance);
            }
        }
        if (!corrected.isEmpty()) {
            Map<String, ReceivedInstance> waiting = corrections.computeIfAbsent(StudyKey.of(study),
                    k -> new LinkedHashMap<>());
            corrected.forEach(i -> waiting.put(i.sopInstanceUid(), i));
            LOG.log(Level.INFO, "Étude pour {0} : {1} instance(s) renvoyée(s) avec un contenu différent, envoyée(s) "
                    + "à la fin du transfert en cours", study.destination(), corrected.size());
        }
        if (!identical.isEmpty()) {
            LOG.log(Level.INFO, "Étude déjà prise en charge par le transfert {0} : {1} instance(s) identique(s) "
                    + "supprimée(s)", active.getFirst().id(), identical.size());
            releaseIncoming(withInstances(study, identical));
        }
        study = withoutInstancesTakenMeanwhile(withInstances(study, fresh));
        if (study.instances().isEmpty()) {
            return;
        }
        packageStudy(openTransfer(active, study), study);
    }

    /**
     * Dernière version empaquetée de chaque instance, dans les transferts en cours (du plus récent au plus ancien).
     * Un transfert encore RECEIVED n'est pas empaqueté, même si ses instances sont déjà enregistrées (arrêt entre
     * l'enregistrement des instances et le passage à PACKAGED) : ses instances sont à empaqueter, pas à supprimer.
     */
    private Map<String, String> packagedVersions(List<Transfer> active) {
        Map<String, String> packaged = new HashMap<>();
        active.stream().filter(t -> t.state() != TransferState.RECEIVED)
                .forEach(t -> transfers.instances(t.id()).forEach((uid, sha256) -> {
                    if (!packaged.containsKey(uid)) {
                        packaged.put(uid, sha256);
                    }
                }));
        return packaged;
    }

    /** Transfert à empaqueter pour cette étude : celui resté {@code RECEIVED} (redémarrage), sinon un nouveau. */
    private Transfer openTransfer(List<Transfer> active, ReceivedStudy study) {
        Optional<Transfer> pending = active.stream().filter(t -> t.state() == TransferState.RECEIVED).findFirst();
        if (pending.isPresent()) {
            LOG.log(Level.INFO, "Transfert {0} repris", pending.get().id());
            return pending.get();
        }
        Transfer transfer = Transfer.received(study.studyInstanceUid(), study.calledAet(), study.destination(),
                study.totalSize(), clock.instant());
        transfers.create(transfer);
        LOG.log(Level.INFO, active.isEmpty() ? "Transfert {0} créé pour {1}"
                : "Transfert {0} créé pour {1} : instances reçues après l''empaquetage de l''étude",
                transfer.id(), transfer.destination());
        return transfer;
    }

    /**
     * Rapproche les instances d'une étude des versions corrigées en attente : seule la plus récente est gardée, le
     * fichier de l'autre est supprimé.
     *
     * @return les instances à prendre en charge
     */
    private List<ReceivedInstance> mergeWithWaiting(ReceivedStudy study) {
        Map<String, ReceivedInstance> waiting = corrections.get(StudyKey.of(study));
        if (waiting == null) {
            return study.instances();
        }
        List<ReceivedInstance> kept = new ArrayList<>();
        for (ReceivedInstance instance : study.instances()) {
            ReceivedInstance other = waiting.get(instance.sopInstanceUid());
            if (other != null && ReceivedFiles.version(other.file()) > ReceivedFiles.version(instance.file())) {
                IncomingFiles.delete(withInstances(study, List.of(instance)));
                continue;
            }
            kept.add(instance);
            waiting.remove(instance.sopInstanceUid());
            if (other != null && !other.file().equals(instance.file())) {
                IncomingFiles.delete(withInstances(study, List.of(other)));
            }
        }
        if (waiting.isEmpty()) {
            corrections.remove(StudyKey.of(study));
        }
        return kept;
    }

    /**
     * Envoie les versions corrigées qui attendaient la fin de ce transfert. Sur une erreur inattendue (base
     * indisponible), elles restent en attente ; leurs fichiers seront de toute façon repris au prochain démarrage.
     */
    void sendCorrections(Transfer finished) {
        StudyKey key = new StudyKey(finished.studyInstanceUid(), finished.calledAet(), finished.destination());
        if (!corrections.containsKey(key)) {
            return;
        }
        later.accept(() -> {
            Map<String, ReceivedInstance> waiting = corrections.get(key);
            if (waiting == null) {
                return;
            }
            List<ReceivedInstance> instances = List.copyOf(waiting.values());
            try {
                handle(new ReceivedStudy(key.studyInstanceUid(), key.calledAet(), key.destination(), Set.of(),
                        instances, clock.instant(), clock.instant()));
            } catch (RuntimeException e) {
                Map<String, ReceivedInstance> again = corrections.computeIfAbsent(key, k -> new LinkedHashMap<>());
                instances.stream().filter(i -> Files.exists(i.file()))
                        .forEach(i -> again.putIfAbsent(i.sopInstanceUid(), i));
                throw e;
            }
        });
    }

    /** Vrai si le fichier reçu est celui qui a été empaqueté ; faux dans le doute (empreinte inconnue). */
    private static boolean sameContent(ReceivedInstance instance, String packagedSha256) {
        try {
            return FileDigests.sha256(instance.file()).equals(packagedSha256);
        } catch (NoSuchFileException e) {
            return true; // déjà pris en charge : rien à envoyer
        } catch (IOException e) {
            throw new UncheckedIOException("Instance reçue illisible : " + instance.file(), e);
        }
    }

    /**
     * Retire les instances sans fichier déjà empaquetées par un transfert précédent, remplacées depuis par une version
     * plus récente. Gardées, elles feraient échouer l'empaquetage des autres. Un fichier absent sans avoir été
     * empaqueté est une perte : il est laissé, pour que le transfert échoue et que cela se voie.
     */
    private ReceivedStudy withoutInstancesTakenMeanwhile(ReceivedStudy study) {
        if (study.instances().stream().allMatch(i -> Files.exists(i.file()))) {
            return study;
        }
        Set<String> packaged = new HashSet<>();
        transfers.findByStudy(study.studyInstanceUid(), study.calledAet(), study.destination()).stream()
                .filter(t -> t.packageGroupId() != null)
                .forEach(t -> packaged.addAll(transfers.instances(t.id()).keySet()));
        List<ReceivedInstance> kept = study.instances().stream()
                .filter(i -> Files.exists(i.file()) || !packaged.contains(i.sopInstanceUid())).toList();
        if (kept.size() < study.instances().size()) {
            LOG.log(Level.WARNING, "Étude pour {0} : {1} instance(s) déjà prise(s) par un transfert précédent : "
                    + "ignorée(s)", study.destination(), study.instances().size() - kept.size());
        }
        return withInstances(study, kept);
    }

    private static ReceivedStudy withInstances(ReceivedStudy study, List<ReceivedInstance> instances) {
        return new ReceivedStudy(study.studyInstanceUid(), study.calledAet(), study.destination(), study.callingAets(),
                instances, study.firstReceivedAt(), study.lastReceivedAt());
    }

    private void packageStudy(Transfer transfer, ReceivedStudy study) {
        List<PackagePart> parts;
        try {
            parts = packager.pack(study, outbox.of(transfer));
        } catch (IOException | RuntimeException e) {
            failure.accept(transfer, "Empaquetage impossible : " + e.getMessage());
            return;
        }
        List<TransferPart> transferParts = parts.stream()
                .map(p -> new TransferPart(transfer.id(), p.index(), p.count(), p.file(), p.size(), p.sha256(),
                        null, false))
                .toList();
        transfers.saveParts(transfer.id(), transferParts);
        Map<String, String> sha256ByInstance = new HashMap<>();
        parts.forEach(p -> p.manifest().instances().forEach(i -> sha256ByInstance.put(i.sopInstanceUid(), i.sha256())));
        transfers.saveInstances(transfer.id(), sha256ByInstance);
        Transfer packaged = transfer.packaged(parts.getFirst().manifest().packageGroupId(), parts.size(),
                clock.instant());
        transfers.update(packaged);
        releaseIncoming(study);
        handOver.accept(packaged);
    }

    /**
     * Supprime les instances reçues, une fois sûr que la base a gardé leur empaquetage : après un arrêt brutal, elle
     * pourrait sinon l'avoir oublié alors que les instances n'existent plus. Dans le doute, elles sont gardées : au
     * prochain démarrage, elles seront reconnues comme déjà empaquetées et supprimées.
     */
    private void releaseIncoming(ReceivedStudy study) {
        try {
            transfers.sync();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Base non forcée sur le disque : instances reçues gardées jusqu'au prochain démarrage",
                    e);
            return;
        }
        IncomingFiles.delete(study);
    }
}
