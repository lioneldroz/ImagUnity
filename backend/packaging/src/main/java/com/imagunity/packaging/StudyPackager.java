package com.imagunity.packaging;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.exam.ReceivedStudy;
import com.imagunity.domain.exam.SeriesPriority;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.domain.storage.FileDigests;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Empaquette une étude reçue en un ou plusieurs paquets {@code .tar.zst}.
 *
 * <p>Contenu d'un paquet :
 * <pre>
 * instances/&lt;Series UID&gt;/&lt;SOP UID&gt;.dcm   fichiers DICOM, octet pour octet
 * manifest.json                             manifeste (dernière entrée)
 * </pre>
 * L'archive est un tar POSIX standard compressé sans perte par zstd : elle reste lisible avec
 * les outils courants ({@code zstd -d paquet.tar.zst && tar xf paquet.tar}).
 *
 * <p>Les identifiants DICOM ne sont pas modifiés et chaque instance porte son empreinte SHA-256 :
 * le destinataire peut attester que l'examen est arrivé complet et identique.
 *
 * <p>Les paquets rendus sont sur le disque, dossiers compris : l'appelant peut supprimer les instances reçues.
 */
public final class StudyPackager {

    private static final System.Logger LOG = System.getLogger(StudyPackager.class.getName());
    private static final String SUFFIX = ".tar.zst";

    /** Ce que les paquets d'une même étude ont en commun. */
    private record Batch(String groupId, String studyInstanceUid, int partCount, PackageManifest.Totals studyTotals,
                         Instant createdAt, Path outputDir) {

        Path file(int index) {
            return outputDir.resolve(groupId + "-" + index + "-of-" + partCount + SUFFIX);
        }

        PackageManifest manifest(int index, List<PackageManifest.SeriesEntry> series) {
            return new PackageManifest(PackageManifest.FORMAT, PackageManifest.VERSION, groupId, index, partCount,
                    studyInstanceUid, createdAt.toString(), studyTotals, series);
        }
    }

    private final PackagingConfig config;
    private final PartPlanner planner;
    private final Clock clock;
    private final DurableFiles.Flusher flusher;

    public StudyPackager(PackagingConfig config) {
        this(config, Clock.systemUTC());
    }

    /** Séries rangées par priorité : les prioritaires dans les premiers paquets. */
    public StudyPackager(PackagingConfig config, SeriesPriority priority) {
        this(config, Clock.systemUTC(), priority);
    }

    StudyPackager(PackagingConfig config, Clock clock) {
        this(config, clock, SeriesPriority.NONE);
    }

    StudyPackager(PackagingConfig config, Clock clock, SeriesPriority priority) {
        this(config, clock, priority, DurableFiles::force);
    }

    StudyPackager(PackagingConfig config, Clock clock, SeriesPriority priority, DurableFiles.Flusher flusher) {
        this.config = config;
        this.planner = new PartPlanner(config.maxPartSize(), priority);
        this.clock = clock;
        this.flusher = flusher;
    }

    /**
     * Produit les paquets de l'étude dans {@code outputDir}. En cas d'échec, aucun paquet partiel ne reste.
     *
     * @return les paquets, dans l'ordre (rang 1 à n)
     */
    public List<PackagePart> pack(ReceivedStudy study, Path outputDir) throws IOException {
        if (study.instances().isEmpty()) {
            throw new IllegalArgumentException("Étude sans instance");
        }
        requireUid(study.studyInstanceUid(), "Study Instance UID");
        for (ReceivedInstance instance : study.instances()) {
            requireUid(instance.seriesInstanceUid(), "Series Instance UID");
            requireUid(instance.sopInstanceUid(), "SOP Instance UID");
        }
        Path top = existingAncestor(outputDir);
        Files.createDirectories(outputDir);

        List<PartPlanner.Part> plan = planner.plan(study.instances());
        long studyBytes = 0;
        for (ReceivedInstance instance : study.instances()) {
            studyBytes += Files.size(instance.file());
        }
        PackageManifest.Totals studyTotals = new PackageManifest.Totals(study.instances().size(), studyBytes);
        Batch batch = new Batch(UUID.randomUUID().toString(), study.studyInstanceUid(), plan.size(), studyTotals,
                clock.instant(), outputDir);

        List<PackagePart> parts = new ArrayList<>();
        try {
            for (int i = 0; i < plan.size(); i++) {
                parts.add(writePart(batch, i + 1, plan.get(i).instances()));
            }
            DurableFiles.forceDirectories(outputDir.toAbsolutePath(), top, flusher);
        } catch (IOException | RuntimeException e) {
            for (PackagePart part : parts) {
                Files.deleteIfExists(part.file());
            }
            throw e;
        }
        LOG.log(Level.INFO, "Étude empaquetée en {0} paquet(s) : {1} instance(s), {2} octets → {3} octets compressés ; "
                + "priorités des paquets : {4}", parts.size(), studyTotals.instances(), studyTotals.bytes(),
                parts.stream().mapToLong(PackagePart::size).sum(), plan.stream().map(PartPlanner.Part::priority).toList());
        return parts;
    }

    private PackagePart writePart(Batch batch, int index, List<ReceivedInstance> instances) throws IOException {
        Path target = batch.file(index);
        Path temp = target.resolveSibling(target.getFileName() + ".part");
        MessageDigest digest = FileDigests.sha256();
        PackageManifest manifest;
        try {
            try (OutputStream file = Files.newOutputStream(temp);
                 OutputStream digested = new DigestOutputStream(new BufferedOutputStream(file), digest);
                 PackageWriter writer = new PackageWriter(digested, config.compressionLevel(), batch.createdAt())) {
                for (ReceivedInstance instance : instances) {
                    writer.add(instance);
                }
                manifest = batch.manifest(index, writer.series());
                writer.finish(manifest);
            }
            // Contenu forcé avant la mise en place : une coupure pourrait sinon laisser un paquet vide sous ce nom.
            flusher.force(temp);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        return new PackagePart(target, manifest, Files.size(target), FileDigests.hex(digest));
    }

    /** Premier dossier déjà présent en remontant depuis {@code dir} : au-dessous, tout sera créé. */
    private static Path existingAncestor(Path dir) {
        Path existing = dir.toAbsolutePath();
        while (!Files.exists(existing)) {
            existing = existing.getParent();
        }
        return existing;
    }

    private static void requireUid(String uid, String what) {
        if (!DicomUids.isValid(uid)) {
            throw new IllegalArgumentException(what + " invalide");
        }
    }
}
