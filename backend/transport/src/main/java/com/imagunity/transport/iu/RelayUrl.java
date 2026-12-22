package com.imagunity.transport.iu;

import java.net.URI;

/** Adresse d'un relais sous une seule forme, sans barre finale : deux écritures du même relais sont égales. */
final class RelayUrl {

    private RelayUrl() {
    }

    static String normalize(String relay) {
        return relay.replaceAll("/+$", "");
    }

    static URI normalize(URI relay) {
        return URI.create(normalize(relay.toString()));
    }
}
