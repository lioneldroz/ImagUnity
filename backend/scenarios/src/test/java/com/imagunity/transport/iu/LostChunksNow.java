package com.imagunity.transport.iu;

import com.imagunity.transport.TransportPort;

/** Recherche des morceaux perdus tout de suite, au lieu d'attendre cinq minutes. */
public final class LostChunksNow {

    private LostChunksNow() {
    }

    public static void check(TransportPort transport) {
        LostChunks lostChunks = ((IuTransport) transport).outgoing().lostChunks();
        lostChunks.watched().forEach(lostChunks::check);
    }

    /** Vrai si plus aucun envoi (ni réception) n'est en cours. */
    public static boolean idle(TransportPort transport) {
        return !((IuTransport) transport).busy();
    }
}
