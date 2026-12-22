package com.imagunity.protocol;

import java.security.SecureRandom;
import java.util.regex.Pattern;

/**
 * Identifiants aléatoires du protocole, en base64url : ils ne disent rien, et ne se devinent pas.
 *
 * <ul>
 *   <li>128 bits (22 caractères) : requête, transfert, message ;</li>
 *   <li>256 bits (43 caractères) : capacité, l'identifiant donnant à lui seul une part de l'accès (morceau, retrait,
 *       file).</li>
 * </ul>
 */
public final class OpaqueIds {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{22}");
    private static final Pattern CAPABILITY = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private OpaqueIds() {
    }

    /** Nouvel identifiant de 128 bits. */
    public static String id() {
        return next(16);
    }

    /** Nouvelle capacité de 256 bits. */
    public static String capability() {
        return next(32);
    }

    /** Vrai si ce texte a la forme d'un identifiant de 128 bits. */
    public static boolean isId(String text) {
        return text != null && ID.matcher(text).matches();
    }

    /** Vrai si ce texte a la forme d'une capacité de 256 bits. */
    public static boolean isCapability(String text) {
        return text != null && CAPABILITY.matcher(text).matches();
    }

    private static String next(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return Codec.base64Url(bytes);
    }
}
