package com.imagunity.config;

import com.imagunity.config.directory.DirectoryProperties;
import com.imagunity.config.transfer.IuTransportProperties;
import com.imagunity.config.web.ConsoleAccessProperties;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Réglages de la box pour les essais : ceux qui ne comptent pas sont absents ou par défaut. */
public final class TestProperties {

    private TestProperties() {
    }

    /** Annuaire, identité en clair. */
    public static DirectoryProperties directory(URI url, Path organizationKey, String organizationCode,
                                                Path identityFile) {
        return directory(url, organizationKey, organizationCode, identityFile, null, null);
    }

    /** Annuaire, avec la phrase de passe de l'identité ou son fichier. */
    public static DirectoryProperties directory(URI url, Path organizationKey, String organizationCode,
                                                Path identityFile, String passphrase, String passphraseFile) {
        return new DirectoryProperties(url, organizationKey, organizationCode, identityFile, Duration.ofMinutes(5),
                passphrase, passphraseFile, false, null, null);
    }

    /** Compte opérateur dont le mot de passe est fixé. */
    public static ConsoleAccessProperties console(String user, String password) {
        return new ConsoleAccessProperties(user, password, Path.of("inutilise.txt"));
    }

    /** Un seul relais. */
    public static IuTransportProperties relay(URI relay, Path stateDir, Duration ttl, int parallel,
                                              Duration keepState, boolean early, String chunkSize) {
        return new IuTransportProperties(relay, stateDir, ttl, parallel, keepState, early, chunkSize, List.of(), 0);
    }
}
