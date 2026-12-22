package com.imagunity.transport.iu.relay;

import java.net.URI;

/** Adresse d'un relais sous une seule forme, sans barre finale : deux écritures du même relais sont égales. */
public final class RelayUrl {

    private RelayUrl() {
    }

    public static String normalize(String relay) {
        return relay.replaceAll("/+$", "");
    }

    public static URI normalize(URI relay) {
        return URI.create(normalize(relay.toString()));
    }
}
