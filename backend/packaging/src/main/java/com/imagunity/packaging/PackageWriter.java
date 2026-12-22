package com.imagunity.packaging;

import com.github.luben.zstd.ZstdOutputStream;
import com.imagunity.domain.exam.ReceivedInstance;
import com.imagunity.domain.storage.FileDigests;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import tools.jackson.databind.json.JsonMapper;

/**
 * Écrit l'archive d'un paquet (tar compressé par zstd) : les instances, dont les empreintes sont relevées au passage,
 * puis le manifeste.
 */
final class PackageWriter implements Closeable {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final TarArchiveOutputStream tar;
    private final FileTime modTime;
    private final Map<String, List<PackageManifest.InstanceEntry>> series = new LinkedHashMap<>();

    /** @param createdAt date portée par toutes les entrées */
    PackageWriter(OutputStream out, int compressionLevel, Instant createdAt) throws IOException {
        tar = new TarArchiveOutputStream(new ZstdOutputStream(out, compressionLevel), "UTF-8");
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
        modTime = FileTime.from(createdAt);
    }

    /** Ajoute une instance, octet pour octet. */
    void add(ReceivedInstance instance) throws IOException {
        String path = PackageManifest.entryPath(instance.seriesInstanceUid(), instance.sopInstanceUid());
        long size = Files.size(instance.file());
        MessageDigest digest = FileDigests.sha256();
        open(path, size);
        try (InputStream in = new DigestInputStream(Files.newInputStream(instance.file()), digest)) {
            if (in.transferTo(tar) != size) {
                throw new IOException("Instance modifiée pendant l'empaquetage");
            }
        }
        tar.closeArchiveEntry();
        series.computeIfAbsent(instance.seriesInstanceUid(), k -> new ArrayList<>())
                .add(new PackageManifest.InstanceEntry(instance.sopInstanceUid(), instance.sopClassUid(),
                        instance.transferSyntaxUid(), path, size, FileDigests.hex(digest)));
    }

    /** Instances ajoutées, par série, telles que le manifeste les décrit. */
    List<PackageManifest.SeriesEntry> series() {
        return series.entrySet().stream().map(e -> new PackageManifest.SeriesEntry(e.getKey(), e.getValue())).toList();
    }

    /** Termine l'archive par le manifeste. */
    void finish(PackageManifest manifest) throws IOException {
        byte[] json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
        open(PackageManifest.ENTRY_NAME, json.length);
        tar.write(json);
        tar.closeArchiveEntry();
        tar.finish();
    }

    private void open(String name, long size) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(size);
        entry.setLastModifiedTime(modTime);
        tar.putArchiveEntry(entry);
    }

    @Override
    public void close() throws IOException {
        tar.close();
    }
}
