package com.imagunity.dicom;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomOutputStream;

/** Fichiers DICOM Part 10 piégés : méta-informations et identifiants corrects, suite du jeu de données fabriquée. */
public final class HostileFiles {

    /** Séquence ({@code ContentSequence}) de longueur non définie, puis un premier élément lui aussi sans longueur. */
    private static final byte[] OPEN_SEQUENCE = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(Integer.rotateLeft(Tag.ContentSequence, 16)).put((byte) 'S').put((byte) 'Q').putShort((short) 0)
            .putInt(-1).putInt(Integer.rotateLeft(Tag.Item, 16)).putInt(-1).array();

    private HostileFiles() {
    }

    /** Suite d'un jeu de données, après ses identifiants. */
    @FunctionalInterface
    public interface Content {
        void write(OutputStream out) throws IOException;
    }

    public static Path write(Path file, Attributes identifiers, String transferSyntax, Content content)
            throws IOException {
        try (DicomOutputStream out = new DicomOutputStream(Files.newOutputStream(file), UID.ExplicitVRLittleEndian)) {
            out.writeDataset(identifiers.createFileMetaInformation(transferSyntax), identifiers);
            out.flush();
            content.write(out);
        }
        return file;
    }

    /** Jeu de données compressé (syntaxe « deflate ») : ses identifiants, puis {@code content}. */
    public static Path deflated(Path file, Attributes identifiers, Content content) throws IOException {
        try (OutputStream raw = Files.newOutputStream(file)) {
            DicomOutputStream meta = new DicomOutputStream(raw, UID.ExplicitVRLittleEndian);
            meta.writeFileMetaInformation(identifiers.createFileMetaInformation(UID.DeflatedExplicitVRLittleEndian));
            meta.flush();
            try (DeflaterOutputStream deflated = new DeflaterOutputStream(raw, new Deflater(9, true));
                 DicomOutputStream out = new DicomOutputStream(deflated, UID.ExplicitVRLittleEndian)) {
                out.writeDataset(null, identifiers);
                out.flush();
                content.write(out);
            }
        }
        return file;
    }

    /** {@code depth} séquences ouvertes l'une dans l'autre : 20 octets par niveau. */
    public static Content nested(int depth) {
        return out -> {
            for (int i = 0; i < depth; i++) {
                out.write(OPEN_SEQUENCE);
            }
        };
    }

    /** En-tête d'un élément privé {@code (0041,element)}, avec cette représentation et cette longueur. */
    public static byte[] header(int element, String vr, int length) {
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0x0041)
                .putShort((short) element).put(vr.getBytes(StandardCharsets.US_ASCII)).putShort((short) 0)
                .putInt(length).array();
    }
}
