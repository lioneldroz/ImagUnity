package com.imagunity.directoryserver;

import com.imagunity.directory.Freshness;
import com.imagunity.directory.SignedDocument;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Annuaires de partenaires simulés. */
record FakePartnerDirectories(Function<URI, List<SignedDocument>> read,
                              Function<URI, Optional<Freshness>> proof) implements PartnerDirectories {

    @Override
    public List<SignedDocument> entries(URI directory) {
        return read.apply(directory);
    }

    @Override
    public Optional<Freshness> freshness(URI directory) {
        return proof.apply(directory);
    }
}
