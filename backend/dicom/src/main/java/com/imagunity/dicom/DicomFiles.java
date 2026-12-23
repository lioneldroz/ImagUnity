package com.imagunity.dicom;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Fragments;
import org.dcm4che3.data.Sequence;
import org.dcm4che3.data.VR;
import org.dcm4che3.io.DicomInputHandler;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.io.DicomInputStream.IncludeBulkData;
import org.dcm4che3.io.DicomStreamException;

/**
 * Lecture des fichiers DICOM venus d'ailleurs (PACS, partenaire), avec une mémoire bornée. dcm4che garde sinon tout le
 * jeu de données, sauf les pixels, et appelle la même méthode pour chaque séquence imbriquée : un petit fichier
 * fabriqué exprès suffit à épuiser la mémoire ou la pile.
 *
 * <p>Tout le fichier est parcouru, mais seuls sont gardés les champs du premier niveau d'au plus {@link #MAX_VALUE}
 * octets : assez pour les contrôles et les règles de routage. Une séquence y figure sans son contenu.
 */
public final class DicomFiles {

    /** Plus longue valeur gardée, en octets. */
    static final int MAX_VALUE = 64 * 1024;
    /** Séquences imbriquées admises : un compte rendu structuré profond en emploie une vingtaine. */
    static final int MAX_DEPTH = 100;
    /** Mémoire admise pour les champs gardés, en octets. */
    private static final long MAX_KEPT = 32L * 1024 * 1024;
    /** Mémoire comptée pour un champ, en plus de sa valeur. */
    private static final int FIELD_COST = 64;
    /** Taille admise d'un jeu de données compressé (syntaxe « deflate »), une fois décompressé. */
    private static final long MAX_INFLATED = 4L * 1024 * 1024 * 1024;

    private DicomFiles() {
    }

    /** Ouvre un fichier DICOM Part 10 ; un fichier hors limites est refusé pendant la lecture. */
    public static DicomInputStream open(Path file) throws IOException {
        return open(file, MAX_INFLATED);
    }

    static DicomInputStream open(Path file, long maxInflated) throws IOException {
        DicomInputStream in = new DicomInputStream(new BufferedInputStream(Files.newInputStream(file)));
        in.setIncludeBulkData(IncludeBulkData.NO);
        in.setDicomInputHandler(new Limits(Math.max(Files.size(file), maxInflated)));
        return in;
    }

    /** Appelé par dcm4che pour chaque champ et chaque élément de séquence. */
    private static final class Limits implements DicomInputHandler {

        private final long maxPosition;
        private long kept;

        Limits(long maxPosition) {
            this.maxPosition = maxPosition;
        }

        @Override
        public void readValue(DicomInputStream in, Attributes attrs) throws IOException {
            check(in);
            long length = in.unsignedLength();
            if (in.vr() == VR.SQ && !in.isExcludeBulkData()) {
                in.readValue(in, attrs); // chaque élément revient dans readValue(in, sequence)
            } else if (length < 0) {
                skipFragments(in);
            } else if (in.level() > 0 || length > MAX_VALUE) {
                in.skipFully(length);
            } else {
                kept += FIELD_COST + length;
                if (kept > MAX_KEPT) {
                    throw new DicomStreamException("En-tête DICOM trop volumineux");
                }
                in.readValue(in, attrs);
            }
        }

        /** Élément de séquence : parcouru, sans être gardé. */
        @Override
        public void readValue(DicomInputStream in, Sequence sequence) throws IOException {
            check(in);
            boolean bigEndian = sequence.getParent().bigEndian();
            if (sequence.isEmpty()) {
                // dcm4che ne contrôle la longueur d'une séquence que si elle n'est pas vide.
                sequence.add(new Attributes(bigEndian, 0));
            }
            if (in.unsignedLength() != 0) {
                in.readItemValue(new Attributes(bigEndian), in.unsignedLength());
            }
        }

        @Override
        public void readValue(DicomInputStream in, Fragments fragments) throws IOException {
            in.skipFully(in.unsignedLength());
        }

        /** Valeur sans longueur (pixels compressés) : une suite de fragments, chacun avec sa longueur. */
        private void skipFragments(DicomInputStream in) throws IOException {
            while (in.readItemHeader()) {
                check(in);
                if (in.unsignedLength() < 0) {
                    throw new DicomStreamException("Fragment DICOM sans longueur");
                }
                in.skipFully(in.unsignedLength());
            }
        }

        private void check(DicomInputStream in) throws IOException {
            if (in.level() > MAX_DEPTH) {
                throw new DicomStreamException("Trop de séquences DICOM imbriquées");
            }
            if (in.getPosition() > maxPosition) {
                throw new DicomStreamException("Jeu de données DICOM trop volumineux une fois décompressé");
            }
        }

        @Override
        public void startDataset(DicomInputStream in) {
            // rien à préparer
        }

        @Override
        public void endDataset(DicomInputStream in) {
            // rien à conclure
        }
    }
}
