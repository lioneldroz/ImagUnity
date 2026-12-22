package com.imagunity.orchestration;

import com.imagunity.domain.transfer.Transfer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Dossier d'envoi : un sous-dossier par transfert, avec ses paquets. */
record Outbox(Path dir) {

    Path of(Transfer transfer) {
        return dir.resolve(transfer.id().toString());
    }

    boolean contains(Transfer transfer) {
        return Files.exists(of(transfer));
    }

    /** Vide le dossier d'un transfert confirmé : ses paquets ne servent plus. */
    void clear(Transfer transfer) {
        LocalFiles.deleteTree(of(transfer));
    }
}
