package com.imagunity.orchestration;

/** Motifs d'échec, venus souvent d'un relais, d'un partenaire ou d'une exception. */
final class Reasons {

    private Reasons() {
    }

    /** Motif sans caractère de contrôle et de longueur bornée, avant d'être journalisé et enregistré. */
    static String clean(String reason) {
        if (reason == null || reason.isBlank()) {
            return "cause non précisée";
        }
        return truncate(reason.replaceAll("\\p{Cntrl}", " ").strip());
    }

    /** Motif limité à ce qu'un accusé peut porter ; {@code null} s'il n'y en a pas. */
    static String truncate(String reason) {
        return reason == null || reason.length() <= TransferAck.MAX_REASON ? reason
                : reason.substring(0, TransferAck.MAX_REASON);
    }
}
