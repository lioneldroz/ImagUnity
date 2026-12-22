package com.imagunity.packaging;

import com.imagunity.domain.exam.DicomUids;
import com.imagunity.domain.storage.FileDigests;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Extraction d'un paquet reçu : lit l'archive entrée par entrée, refuse ce qui n'est pas admis et tient les limites de
 * volume, de nombre et d'en-têtes. Sert une seule fois.
 */
final class PackageExtraction {

    static final int MAX_MANIFEST_SIZE = 16 * 1024 * 1024;
    /** En-têtes admis entre deux entrées, une fois décompressés : un paquet normal en emploie quelques kilo-octets. */
    private static final int MAX_HEADERS_SIZE = 64 * 1024;
    /** Plus long nom admis : deux UID de 64 caractères. */
    private static final int MAX_NAME_LENGTH = PackageManifest.entryPath("1".repeat(64), "1".repeat(64)).length();
    private static final Pattern ENTRY = Pattern.compile(
            "instances/(" + DicomUids.REGEX + ")/(" + DicomUids.REGEX + ")\\.dcm");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Fichier extrait ; taille et empreinte connues une fois l'écriture finie. */
    record Extracted(Path file, long size, String sha256) {
    }

    private final Path targetDir;
    private final long maxUnpackedSize;
    private final int maxInstances;
    private final Map<String, Extracted> files = new HashMap<>();
    private PackageManifest manifest;
    private long total;

    PackageExtraction(Path targetDir, long maxUnpackedSize, int maxInstances) {
        this.targetDir = targetDir;
        this.maxUnpackedSize = maxUnpackedSize;
        this.maxInstances = maxInstances;
    }

    /** Extrait toute l'archive, déjà décompressée ; l'appelant ferme le flux. */
    void extract(InputStream archive) throws IOException {
        BoundedInput bounded = new BoundedInput(archive);
        TarArchiveInputStream tar = new TarArchiveInputStream(bounded, "UTF-8");
        bounded.allow(MAX_HEADERS_SIZE);
        TarArchiveEntry entry;
        while ((entry = tar.getNextEntry()) != null) {
            // Le contenu de cette entrée, puis les en-têtes de la suivante.
            bounded.allow(Math.addExact(entry.getSize(), MAX_HEADERS_SIZE));
            if (manifest != null) {
                throw new PackageIntegrityException("Entrée après le manifeste");
            }
            requireOrdinaryFile(entry);
            if (entry.getName().equals(PackageManifest.ENTRY_NAME)) {
                manifest = readManifest(tar, entry);
            } else {
                extractInstance(tar, entry);
            }
        }
    }

    /** Manifeste du paquet, {@code null} s'il est absent. */
    PackageManifest manifest() {
        return manifest;
    }

    /** Fichiers extraits, par chemin dans l'archive. */
    Map<String, Extracted> files() {
        return files;
    }

    /** Supprime les fichiers extraits, même incomplets. */
    void discard() throws IOException {
        for (Extracted extracted : files.values()) {
            Files.deleteIfExists(extracted.file());
        }
    }

    private static void requireOrdinaryFile(TarArchiveEntry entry) throws PackageIntegrityException {
        // Type explicite : isFile() de Commons Compress accepte aussi les liens symboliques.
        byte type = entry.getLinkFlag();
        if (type != TarConstants.LF_NORMAL && type != TarConstants.LF_OLDNORM) {
            throw new PackageIntegrityException("Entrée non admise (dossier, lien ou fichier spécial)");
        }
        // Fichier creux (en-têtes PAX GNU.sparse) : type « fichier ordinaire », mais la lecture rend sa taille réelle,
        // sans rapport avec la taille déclarée que compte la limite (bombe de décompression).
        if (entry.isSparse() || entry.getRealSize() != entry.getSize()) {
            throw new PackageIntegrityException("Entrée creuse (sparse) non admise");
        }
    }

    private void extractInstance(InputStream tar, TarArchiveEntry entry) throws IOException {
        String name = entry.getName();
        Path out = target(name);
        if (files.containsKey(name)) {
            throw new PackageIntegrityException("Instance en double dans le paquet");
        }
        if (files.size() == maxInstances) {
            throw new PackageIntegrityException("Trop d'instances dans le paquet");
        }
        total += entry.getSize();
        if (total > maxUnpackedSize) {
            throw new PackageIntegrityException("Volume décompressé supérieur à la limite");
        }
        Files.createDirectories(out.getParent());
        MessageDigest digest = FileDigests.sha256();
        long size;
        try (OutputStream os = Files.newOutputStream(out, StandardOpenOption.CREATE_NEW)) {
            // Enregistré avant l'écriture : supprimé en cas d'échec, même partiel.
            files.put(name, new Extracted(out, -1, null));
            size = copyAtMost(new DigestInputStream(tar, digest), os, entry.getSize());
        }
        files.put(name, new Extracted(out, size, FileDigests.hex(digest)));
    }

    /** Fichier à écrire pour cette entrée : seuls les noms formés de deux UID valides sont admis. */
    private Path target(String name) throws PackageIntegrityException {
        // Longueur d'abord : sur un nom sans fin, l'expression régulière épuiserait la pile.
        if (name.length() <= MAX_NAME_LENGTH) {
            Matcher m = ENTRY.matcher(name);
            if (m.matches() && DicomUids.isValid(m.group(1)) && DicomUids.isValid(m.group(2))) {
                return targetDir.resolve(m.group(1)).resolve(m.group(2) + ".dcm");
            }
        }
        throw new PackageIntegrityException("Nom d'entrée non admis");
    }

    /**
     * Copie au plus {@code max} octets ; au-delà, refus. La taille déclarée par l'archive borne ainsi vraiment ce qui
     * est écrit, quelle que soit la façon dont le lecteur tar la calcule.
     */
    private static long copyAtMost(InputStream in, OutputStream out, long max) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long copied = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            copied += n;
            if (copied > max) {
                throw new PackageIntegrityException("Entrée plus longue que sa taille déclarée");
            }
            out.write(buffer, 0, n);
        }
        return copied;
    }

    private static PackageManifest readManifest(InputStream tar, TarArchiveEntry entry) throws IOException {
        if (entry.getSize() > MAX_MANIFEST_SIZE) {
            throw new PackageIntegrityException("Manifeste trop volumineux");
        }
        ByteArrayOutputStream json = new ByteArrayOutputStream((int) entry.getSize());
        copyAtMost(tar, json, MAX_MANIFEST_SIZE);
        try {
            return MAPPER.readValue(json.toByteArray(), PackageManifest.class);
        } catch (JacksonException e) {
            throw new PackageIntegrityException("Manifeste illisible", e);
        }
    }
}
