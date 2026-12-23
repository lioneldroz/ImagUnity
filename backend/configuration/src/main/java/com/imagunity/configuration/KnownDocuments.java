package com.imagunity.configuration;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SignedDocument;
import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Documents de configuration vérifiés que la box a déjà vus, les {@value #REMEMBERED} plus récents. Quand la box n'est
 * plus visée par le document appliqué, elle se replie sur le plus récent d'entre eux qui la vise encore : un service
 * d'annuaire compromis ne peut pas lui en faire appliquer un plus ancien en cachant les autres.
 */
final class KnownDocuments {

    private static final Logger LOG = LoggerFactory.getLogger(KnownDocuments.class);
    static final int REMEMBERED = 32;

    /** Document vérifié, et la configuration qu'il porte. */
    record Verified(SignedDocument document, CentralConfiguration configuration) {

        long sequence() {
            return configuration.sequence();
        }
    }

    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Clock clock;
    private final TreeMap<Long, Verified> documents = new TreeMap<>();
    /** Documents écartés déjà signalés au journal, parmi ceux de la dernière lecture. */
    private final Set<SignedDocument> discarded = new HashSet<>();

    KnownDocuments(String organization, HybridPublicKey organizationKey, Clock clock) {
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.clock = clock;
    }

    /**
     * Vérifie un document avec la clé épinglée du responsable.
     *
     * @throws DirectoryException s'il est refusé, avec la raison
     */
    Verified verify(SignedDocument document) {
        return new Verified(document, CentralConfiguration.verify(document, organization, organizationKey, clock));
    }

    /** Documents publiés qui se vérifient ; les autres sont écartés, et signalés une fois tant qu'ils sont publiés. */
    List<Verified> verified(List<SignedDocument> published) {
        discarded.retainAll(new HashSet<>(published));
        return published.stream().map(this::verifiedOrDiscarded).flatMap(Optional::stream).toList();
    }

    private Optional<Verified> verifiedOrDiscarded(SignedDocument document) {
        try {
            return Optional.of(verify(document));
        } catch (DirectoryException e) {
            if (discarded.add(document)) {
                LOG.warn("Document de configuration écarté : {}", e.getMessage());
            }
            return Optional.empty();
        }
    }

    /** Reprend les documents gardés avant l'arrêt, revérifiés. */
    void restore(List<String> documents) {
        for (String json : documents) {
            try {
                add(verify(SignedDocument.fromJson(json)));
            } catch (RuntimeException e) {
                LOG.warn("Document de configuration gardé, écarté : {}", e.getMessage());
            }
        }
    }

    /** Retient un document vérifié ; @return vrai s'il est nouveau et gardé */
    boolean add(Verified document) {
        long sequence = document.sequence();
        if (contains(document) || documents.size() >= REMEMBERED && sequence < documents.firstKey()) {
            return false;
        }
        documents.put(sequence, document);
        while (documents.size() > REMEMBERED) {
            documents.pollFirstEntry();
        }
        return true;
    }

    boolean contains(Verified document) {
        return documents.containsKey(document.sequence());
    }

    Collection<Verified> all() {
        return documents.values();
    }

    /** Forme gardée sur le disque. */
    List<String> toJson() {
        return documents.values().stream().map(d -> d.document().toJson()).toList();
    }
}
