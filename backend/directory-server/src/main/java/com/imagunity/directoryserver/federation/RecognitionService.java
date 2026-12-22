package com.imagunity.directoryserver.federation;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.RecognitionVerifier;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.ConflictException;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.common.Outcome;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

/** Accords avec les organisations partenaires : reconnaissances signées et déposées par le responsable. */
public class RecognitionService {

    private static final Logger LOG = LoggerFactory.getLogger(RecognitionService.class);

    private final RecognitionStore store;
    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Clock clock;
    /** Reconnaissances écartées, déjà signalées dans le journal. */
    private final Set<SignedDocument> discarded = ConcurrentHashMap.newKeySet();

    public RecognitionService(RecognitionStore store, String organization, HybridPublicKey organizationKey,
                              Clock clock) {
        this.store = store;
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.clock = clock;
    }

    /** Vérification sans mémoire des numéros : ils sont contrôlés contre la base. */
    private Recognition verify(SignedDocument document) {
        return new RecognitionVerifier(organization, organizationKey, SerialMemory.inMemory()).verify(document);
    }

    /** Dépôt d'une reconnaissance par le responsable. */
    @Transactional
    public Outcome publish(SignedDocument document) {
        Recognition recognition;
        try {
            recognition = verify(document);
        } catch (DirectoryException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
        String partner = recognition.partner().fingerprint();
        OptionalLong highest = store.highestSerial(partner);
        if (highest.isPresent() && recognition.serial() < highest.getAsLong()) {
            throw new ConflictException("Retour en arrière : la reconnaissance de « "
                    + recognition.partner().organization() + " » est déjà au n° " + highest.getAsLong());
        }
        if (highest.isPresent() && recognition.serial() == highest.getAsLong()) {
            if (store.find(partner, recognition.serial()).orElseThrow().equals(document)) {
                return Outcome.UNCHANGED;
            }
            throw new ConflictException("Une autre reconnaissance n° " + recognition.serial()
                    + " est déjà publiée pour « " + recognition.partner().organization() + " »");
        }
        try {
            store.save(recognition, document, clock.instant());
        } catch (DuplicateKeyException e) {
            throw new ConflictException("Une autre reconnaissance n° " + recognition.serial()
                    + " vient d'être publiée pour « " + recognition.partner().organization() + " »");
        }
        LOG.info("Reconnaissance publiée : « {} » (empreinte {}), n° {}{}", recognition.partner().organization(),
                recognition.partner().shortCode(), recognition.serial(), recognition.revoked() ? " (révocation)" : "");
        return Outcome.PUBLISHED;
    }

    /** Reconnaissance courante de chaque partenaire, active ou non. */
    public List<SignedDocument> current() {
        return store.current();
    }

    /**
     * Reconnaissances des partenaires dont l'accord est actif. Celles qui ne se vérifient plus (clé du responsable
     * remplacée) sont écartées : le responsable les signe de nouveau.
     */
    public List<Recognition> active() {
        return store.current().stream().flatMap(this::verified)
                .filter(r -> r.statusAt(clock.instant()) == BoxEntry.Status.ACTIVE).toList();
    }

    private Stream<Recognition> verified(SignedDocument document) {
        try {
            return Stream.of(verify(document));
        } catch (DirectoryException e) {
            if (discarded.add(document)) {
                LOG.warn("Reconnaissance publiée écartée : {}", e.getMessage());
            }
            return Stream.empty();
        }
    }

    /** Reconnaissance active de ce partenaire (empreinte de sa clé), s'il y en a une. */
    public Optional<Recognition> active(String partner) {
        return active().stream().filter(r -> r.partner().fingerprint().equals(partner)).findFirst();
    }
}
