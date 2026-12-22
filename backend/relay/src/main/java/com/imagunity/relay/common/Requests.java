package com.imagunity.relay.common;

import com.imagunity.directory.Digests;
import com.imagunity.protocol.Codec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.HttpStatus;

/** Lecture des corps de requête. */
public final class Requests {

    /** Empreinte d'un corps vide. */
    public static final String EMPTY = Digests.hex(new byte[0]);
    /** Demande de création : quelques champs et au plus 16 clés de retrait. */
    public static final int MAX_CREATE = 16 * 1024;

    private Requests() {
    }

    /**
     * Demande de création, lue avec une limite avant toute authentification : un corps énorme n'épuise pas la mémoire
     * du relais.
     *
     * @throws RelayException 413 au-delà de {@link #MAX_CREATE} octets
     */
    public static byte[] creation(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_CREATE + 1);
        if (body.length > MAX_CREATE) {
            throw new RelayException(HttpStatus.CONTENT_TOO_LARGE, "Demande de création trop longue");
        }
        return body;
    }

    /** @throws RelayException 400 si la demande est illisible */
    public static <T> T parse(byte[] body, Class<T> type) {
        T request;
        try {
            request = Codec.json().readValue(body, type);
        } catch (RuntimeException e) {
            request = null;
        }
        if (request == null) { // illisible, ou « null »
            throw new RelayException(HttpStatus.BAD_REQUEST, "Demande de création illisible");
        }
        return request;
    }
}
