package com.imagunity.directoryserver;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.FreshnessProof;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lecture des annuaires des partenaires dont l'accord est actif : ce qui se vérifie avec leur clé est gardé, pour être
 * relayé par {@link PartnerRelay}.
 */
public class PartnerReader {

    private static final Logger LOG = LoggerFactory.getLogger(PartnerReader.class);

    private final RecognitionStore store;
    private final RecognitionService recognitions;
    private final PartnerDirectories directories;
    private final Clock clock;

    public PartnerReader(RecognitionStore store, RecognitionService recognitions, PartnerDirectories directories,
                         Clock clock) {
        this.store = store;
        this.recognitions = recognitions;
        this.directories = directories;
        this.clock = clock;
    }

    /** Lit l'annuaire de chaque partenaire. */
    public void refresh() {
        for (Recognition r : recognitions.active()) {
            directories.reading(URI.create(r.partner().directory()), () -> refresh(r.partner()));
        }
    }

    private void refresh(Recognition.Partner p) {
        // Preuve de fraîcheur d'abord : plus ancienne que les entrées lues ensuite, elle n'en signale aucune à tort.
        try {
            directories.freshness(URI.create(p.directory())).ifPresent(f -> {
                FreshnessProof proof = f.verify(p.organization(), p.publicKey(),
                        clock.instant());
                if (store.partnerFreshness(p.fingerprint()).filter(f::replacedBy).isPresent()) {
                    throw new DirectoryException("signée par une clé déléguée depuis remplacée");
                }
                store.savePartnerFreshness(p.fingerprint(), f, proof.issuedAt(), clock.instant());
            });
        } catch (DirectoryException e) {
            LOG.warn("Preuve de fraîcheur de « {} » écartée : {}", p.organization(), e.getMessage());
        }
        List<SignedDocument> documents;
        try {
            documents = directories.entries(URI.create(p.directory()));
        } catch (DirectoryException e) {
            LOG.warn("Annuaire de « {} » illisible : {}", p.organization(), e.getMessage());
            return;
        }
        EntryVerifier entries = new EntryVerifier(p.organization(), p.publicKey(), SerialMemory.inMemory(), clock);
        int relayed = 0;
        int rejected = 0;
        for (SignedDocument document : documents) {
            try {
                BoxEntry entry = entries.verify(document).entry();
                if (store.savePartnerEntry(p.fingerprint(), entry.boxId(), entry.serial(), document,
                        clock.instant())) {
                    relayed++;
                }
            } catch (DirectoryException e) {
                rejected++;
            }
        }
        if (relayed > 0 || rejected > 0) {
            LOG.info("Annuaire de « {} » : {} entrée(s) nouvelle(s) relayée(s), {} écartée(s)", p.organization(),
                    relayed, rejected);
        }
    }
}
