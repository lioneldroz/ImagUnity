package com.imagunity.relay.chunks;

import com.imagunity.relay.common.RelayException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * Téléversements en cours : chacun est écrit dans un fichier temporaire de {@code <dossier>/.tmp}, sur le disque du
 * relais, puis vérifié avant d'être mis en place dans le stockage ({@link ChunkContents}), disque ou S3.
 */
public final class IncomingChunks {

    /** Âge au-delà duquel un fichier temporaire est un reste d'arrêt brutal (aucun téléversement ne dure autant). */
    static final Duration STALE_TEMPORARY = Duration.ofHours(6);

    private final Path directory;

    public IncomingChunks(Path root) throws IOException {
        this.directory = root.toAbsolutePath().normalize().resolve(".tmp");
        Files.createDirectories(directory);
        purgeTemporary(Instant.now().minus(STALE_TEMPORARY));
    }

    /** Supprime les fichiers temporaires laissés par un arrêt brutal ; @return leur nombre */
    int purgeTemporary(Instant before) throws IOException {
        int purged = 0;
        try (var temps = Files.list(directory)) {
            for (Path temp : temps.toList()) {
                if (Files.getLastModifiedTime(temp).toInstant().isBefore(before) && Files.deleteIfExists(temp)) {
                    purged++;
                }
            }
        }
        return purged;
    }

    Path directory() {
        return directory;
    }

    /**
     * Téléversement reçu.
     *
     * @param temp   fichier temporaire
     * @param size   octets reçus
     * @param sha256 empreinte du contenu reçu, en hexadécimal
     */
    public record Received(Path temp, long size, String sha256) {
    }

    /** Écrit au plus {@code limit} + 1 octets du flux dans un fichier temporaire, en calculant l'empreinte. */
    public Received receive(InputStream in, long limit) throws IOException {
        Path temp = directory.resolve(UUID.randomUUID() + ".part");
        MessageDigest digest = sha256();
        long size;
        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(temp), digest)) {
            size = in.transferTo(new LimitedOutputStream(out, limit + 1));
        } catch (TooLarge e) {
            Files.deleteIfExists(temp);
            throw new RelayException(HttpStatus.CONTENT_TOO_LARGE, e.getMessage());
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        return new Received(temp, size, HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Corps plus gros que le morceau annoncé. */
    static final class TooLarge extends IOException {

        TooLarge() {
            super("Morceau plus gros qu'annoncé");
        }
    }

    /** Coupe l'écriture au-delà de la limite (le relais refuse ensuite le morceau). */
    private static final class LimitedOutputStream extends OutputStream {

        private final OutputStream out;
        private long remaining;

        LimitedOutputStream(OutputStream out, long limit) {
            this.out = out;
            this.remaining = limit;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > remaining) {
                throw new TooLarge();
            }
            out.write(b, off, len);
            remaining -= len;
        }
    }
}
