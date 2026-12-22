package com.imagunity.directoryserver.federation;

import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.Freshness;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.SignedRead;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Accès aux annuaires des partenaires. */
public interface PartnerDirectories {

    /**
     * Entrées publiées par cet annuaire, non vérifiées.
     *
     * @throws DirectoryException s'il est injoignable ou répond mal
     */
    List<SignedDocument> entries(URI directory);

    /**
     * Preuve de fraîcheur de cet annuaire, non vérifiée ; vide s'il n'en publie pas.
     *
     * @throws DirectoryException s'il est injoignable ou répond mal
     */
    default Optional<Freshness> freshness(URI directory) {
        return Optional.empty();
    }

    /** Entoure la lecture d'un annuaire et son enregistrement : voir {@link DirectoryClient#reading}. */
    default void reading(URI directory, Runnable work) {
        work.run();
    }

    /**
     * Annuaires lus par HTTP, un client par annuaire pour garder son curseur (lecture par différence).
     *
     * @param reader signe les lectures avec la clé de fraîcheur de cette organisation (lecture réservée chez le
     *               partenaire) ; {@code null} sans clé de fraîcheur
     */
    static PartnerDirectories http(SignedRead reader) {
        Map<URI, DirectoryClient> clients = new ConcurrentHashMap<>();
        return new PartnerDirectories() {
            private DirectoryClient client(URI directory) {
                return clients.computeIfAbsent(directory, d -> {
                    DirectoryClient client = new DirectoryClient(d, Duration.ofSeconds(20));
                    return reader == null ? client : client.readAs(reader);
                });
            }

            @Override
            public List<SignedDocument> entries(URI directory) {
                return client(directory).fetch();
            }

            @Override
            public Optional<Freshness> freshness(URI directory) {
                return client(directory).fetchFreshness();
            }

            @Override
            public void reading(URI directory, Runnable work) {
                client(directory).reading(work);
            }
        };
    }
}
