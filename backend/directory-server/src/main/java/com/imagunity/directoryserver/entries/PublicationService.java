package com.imagunity.directoryserver.entries;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.ConflictException;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.common.Outcome;
import java.time.Clock;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dépôt d'une entrée par le responsable. Le service revérifie la signature et refuse les retours en arrière ; les box
 * revérifient tout de leur côté, le service n'étant pas de confiance.
 */
public class PublicationService {

    private static final Logger LOG = LoggerFactory.getLogger(PublicationService.class);

    private final EntryStore store;
    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Clock clock;
    private final Consumer<UUID> published;

    public PublicationService(EntryStore store, String organization, HybridPublicKey organizationKey, Clock clock) {
        this(store, organization, organizationKey, clock, boxId -> { });
    }

    /** @param published prévenu de chaque entrée publiée (sa demande d'enrôlement n'attend plus) */
    public PublicationService(EntryStore store, String organization, HybridPublicKey organizationKey, Clock clock,
                              Consumer<UUID> published) {
        this.store = store;
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.clock = clock;
        this.published = published;
    }

    /** Longueur maximale du nom de box (colonne {@code display_name}). */
    public static final int MAX_DISPLAY_NAME = 256;

    @Transactional
    public Outcome publish(SignedDocument document) {
        BoxEntry entry;
        try {
            // Sans mémoire des numéros : ils sont contrôlés contre la base.
            entry = new EntryVerifier(organization, organizationKey, SerialMemory.inMemory(), clock).verify(document)
                    .entry();
        } catch (DirectoryException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
        if (entry.displayName().length() > MAX_DISPLAY_NAME) {
            throw new InvalidDocumentException("Nom de box trop long (" + MAX_DISPLAY_NAME + " caractères au plus)");
        }
        OptionalLong highest = store.highestSerial(entry.boxId());
        if (highest.isPresent() && entry.serial() < highest.getAsLong()) {
            throw new ConflictException("Retour en arrière : la box " + entry.boxId() + " est déjà au n° "
                    + highest.getAsLong());
        }
        if (highest.isPresent() && entry.serial() == highest.getAsLong()) {
            if (store.find(entry.boxId(), entry.serial()).orElseThrow().equals(document)) {
                return Outcome.UNCHANGED;
            }
            throw new ConflictException("Une autre entrée n° " + entry.serial() + " est déjà publiée pour la box "
                    + entry.boxId());
        }
        try {
            store.save(entry, document, clock.instant());
        } catch (DuplicateKeyException e) {
            // Même numéro publié au même moment par une autre requête.
            throw new ConflictException("Une autre entrée n° " + entry.serial() + " vient d'être publiée pour la box "
                    + entry.boxId());
        }
        published.accept(entry.boxId());
        LOG.info("Entrée publiée : box {} « {} », n° {}{}", entry.boxId(), entry.displayName(), entry.serial(),
                entry.revoked() ? " (révocation)" : "");
        return Outcome.PUBLISHED;
    }
}
