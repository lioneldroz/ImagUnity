package com.imagunity.packaging;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Flux décompressé d'un paquet reçu, lu sous quota : le lecteur tar charge en mémoire les en-têtes de l'archive (nom
 * long, attributs PAX) sans limite de taille, et quelques kilo-octets compressés peuvent en contenir des gigaoctets.
 */
final class BoundedInput extends FilterInputStream {

    private long allowed;

    BoundedInput(InputStream in) {
        super(in);
    }

    /** Autorise la lecture de {@code bytes} octets à partir d'ici ; au-delà, le paquet est refusé. */
    void allow(long bytes) {
        allowed = bytes;
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        count(b < 0 ? 0 : 1);
        return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int n = super.read(buffer, offset, length);
        count(Math.max(n, 0));
        return n;
    }

    @Override
    public long skip(long bytes) throws IOException {
        // Un octet de plus que permis suffit à refuser : inutile de décompresser le reste.
        long n = super.skip(Math.min(bytes, allowed + 1));
        count(n);
        return n;
    }

    private void count(long bytes) throws PackageIntegrityException {
        allowed -= bytes;
        if (allowed < 0) {
            throw new PackageIntegrityException("En-têtes de l'archive trop volumineux");
        }
    }
}
