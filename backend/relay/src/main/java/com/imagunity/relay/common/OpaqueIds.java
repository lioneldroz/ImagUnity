package com.imagunity.relay.common;

import com.imagunity.protocol.Codec;
import java.security.SecureRandom;

/** Identifiants aléatoires attribués par le relais : ils ne disent rien, et ne se devinent pas. */
public final class OpaqueIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private OpaqueIds() {
    }

    /** Capacité (morceau, retrait, file) : 256 bits, 43 caractères. */
    public static String capability() {
        return next(32);
    }

    /** Message d'une file : 128 bits, 22 caractères. */
    public static String message() {
        return next(16);
    }

    private static String next(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return Codec.base64Url(bytes);
    }
}
