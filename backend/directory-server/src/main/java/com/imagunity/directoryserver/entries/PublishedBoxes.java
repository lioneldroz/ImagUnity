package com.imagunity.directoryserver.entries;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Box de l'annuaire, d'après leur entrée courante, revérifiée à chaque lecture avec la clé du responsable. Une entrée
 * qui ne se vérifie plus est ignorée.
 */
public class PublishedBoxes {

    private final EntryStore entries;
    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Clock clock;

    public PublishedBoxes(EntryStore entries, String organization, HybridPublicKey organizationKey, Clock clock) {
        this.entries = entries;
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.clock = clock;
    }

    /** Toutes les box, actives ou non, par nom. */
    public List<BoxEntry> all() {
        return entries.current().stream().flatMap(document -> verified(document).stream()).toList();
    }

    /** Entrée de cette box si elle est active : ni révoquée, ni expirée. */
    public Optional<BoxEntry> active(UUID boxId) {
        return entries.current(boxId).flatMap(this::verified)
                .filter(entry -> entry.statusAt(clock.instant()) == BoxEntry.Status.ACTIVE);
    }

    private Optional<BoxEntry> verified(SignedDocument document) {
        try {
            // Sans mémoire des numéros : la base donne toujours l'entrée au numéro le plus haut.
            return Optional.of(new EntryVerifier(organization, organizationKey, SerialMemory.inMemory(), clock)
                    .verify(document).entry());
        } catch (DirectoryException e) {
            return Optional.empty();
        }
    }
}
