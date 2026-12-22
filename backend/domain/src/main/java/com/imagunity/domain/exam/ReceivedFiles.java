package com.imagunity.domain.exam;

import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Nom des fichiers du dossier de réception : {@code <SOP Instance UID>_<version>.dcm}.
 *
 * <p>Une même instance reçue deux fois donne deux fichiers : la première version peut être en cours d'empaquetage
 * quand la seconde, peut-être corrigée, arrive. La version croît à chaque réception. Un fichier sans version
 * ({@code <SOP Instance UID>.dcm}, versions antérieures de la box) est le plus ancien : version 0.
 */
public final class ReceivedFiles {

    public static final String SUFFIX = ".dcm";

    /** Un UID ne contient jamais {@code _} : le nom se découpe sans ambiguïté. */
    private static final Pattern VERSIONED = Pattern.compile("(.+)_([0-9]{1,18})");

    private ReceivedFiles() {
    }

    /** Nom du fichier de cette version de l'instance. */
    public static String name(String sopInstanceUid, long version) {
        return sopInstanceUid + "_" + version + SUFFIX;
    }

    /** Instance rangée dans ce fichier, dont le nom finit par {@link #SUFFIX}. */
    public static String sopInstanceUid(Path file) {
        Matcher m = VERSIONED.matcher(baseName(file));
        return m.matches() ? m.group(1) : baseName(file);
    }

    /** Version rangée dans ce fichier ; 0 si son nom n'en porte pas. */
    public static long version(Path file) {
        Matcher m = VERSIONED.matcher(baseName(file));
        return m.matches() ? Long.parseLong(m.group(2)) : 0;
    }

    private static String baseName(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(SUFFIX) ? name.substring(0, name.length() - SUFFIX.length()) : name;
    }
}
