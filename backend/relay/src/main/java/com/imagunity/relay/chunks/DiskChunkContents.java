package com.imagunity.relay.chunks;

import com.imagunity.domain.storage.DurableFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.OptionalLong;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

/** Morceaux sur le disque du relais : {@code <dossier>/<2 premiers caractères>/<senderId>}, mis en place d'un coup. */
public final class DiskChunkContents implements ChunkContents {

    private final Path root;
    private final DurableFiles.Flusher flusher;

    public DiskChunkContents(Path root) throws IOException {
        this(root, DurableFiles::force);
    }

    /** @param flusher écriture forcée, remplaçable dans les tests */
    DiskChunkContents(Path root, DurableFiles.Flusher flusher) throws IOException {
        this.flusher = flusher;
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
    }

    Path path(String senderId) {
        return root.resolve(senderId.substring(0, 2)).resolve(senderId);
    }

    /** Forcé sur le disque avant de rendre la main : l'émetteur oublie un morceau annoncé reçu. */
    @Override
    public void commit(IncomingChunks.Received received, String senderId) throws IOException {
        Path target = path(senderId);
        Files.createDirectories(target.getParent());
        flusher.force(received.temp());
        Files.move(received.temp(), target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.forceDirectories(target.getParent(), root, flusher);
    }

    @Override
    public boolean holds(String senderId, long size) throws IOException {
        Path file = path(senderId);
        return Files.isRegularFile(file) && Files.size(file) == size;
    }

    @Override
    public void delete(String senderId) throws IOException {
        Files.deleteIfExists(path(senderId));
    }

    @Override
    public Resource open(String senderId, long size) {
        return new FileSystemResource(path(senderId));
    }

    @Override
    public OptionalLong usableSpace() throws IOException {
        return OptionalLong.of(Files.getFileStore(root).getUsableSpace());
    }

    @Override
    public String toString() {
        return "disque, " + root;
    }
}
