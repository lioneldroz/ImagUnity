package com.imagunity.orchestration;

import com.imagunity.directory.SealedFiles;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Nom des paquets : {@code <groupe>-<rang>-of-<nombre>.tar.zst}, suivi de {@code .iu1} si le paquet est chiffré. */
final class PacketName {

    private static final String GROUP = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern GROUP_ID = Pattern.compile(GROUP);
    private static final Pattern NAME = Pattern.compile("(" + GROUP
            + ")-([1-9][0-9]{0,3})-of-([1-9][0-9]{0,3})\\.tar\\.zst(\\.iu1)?");

    private PacketName() {
    }

    static boolean isValid(String fileName) {
        return NAME.matcher(fileName).matches();
    }

    static boolean isGroupId(String groupId) {
        return groupId != null && GROUP_ID.matcher(groupId).matches();
    }

    /** Groupe du paquet de ce nom ; vide si le nom n'est pas conforme. */
    static String groupOf(String fileName) {
        Matcher name = NAME.matcher(fileName);
        return name.matches() ? name.group(1) : "";
    }

    /** Vrai si c'est le nom de ce paquet, en clair ou chiffré. */
    static boolean matches(String fileName, String groupId, int index, int count) {
        String expected = groupId + "-" + index + "-of-" + count + ".tar.zst";
        return expected.equals(fileName) || (expected + SealedFiles.EXTENSION).equals(fileName);
    }
}
