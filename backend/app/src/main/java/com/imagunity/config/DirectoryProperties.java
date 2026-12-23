package com.imagunity.config;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Annuaire signé, côté box ({@code imagunity.directory.*}) : obligatoire. Seuls les partenaires liés à une box active
 * de l'annuaire sont acceptés, et la configuration de la box en vient (configuration centrale).
 *
 * @param url              service d'annuaire de l'organisation
 * @param organizationKey  clé publique du responsable ({@code .pub.json})
 * @param organizationCode empreinte courte du responsable, recopiée par l'installateur après vérification hors bande ;
 *                         la box refuse de démarrer si elle ne correspond pas à la clé
 * @param identityFile     clé privée de la box (créée au premier démarrage) ; son identifiant est à côté ({@code .id})
 * @param syncInterval     intervalle entre deux lectures de l'annuaire
 * @param identityPassphrase     phrase de passe qui chiffre la clé de la box (vide : clé en clair, déconseillé)
 * @param identityPassphraseFile fichier qui la contient (secret Docker, par exemple) ; prioritaire sur la précédente
 * @param identityTpm            protège les clés de la box par un secret scellé dans son TPM (au lieu de la phrase de
 *                               passe, qui ne sert plus qu'une dernière fois pour la migration)
 * @param identityTpmPcrs        registres PCR auxquels lier le secret, par exemple {@code sha256:0,7} (vide : aucun)
 * @param enrollmentCode         code d'enrôlement donné par le responsable (vide : aucun) ; la box l'utilise pour
 *                               prouver l'origine de la demande d'enrôlement qu'elle envoie à l'annuaire
 */
@ConfigurationProperties("imagunity.directory")
public record DirectoryProperties(
        URI url,
        Path organizationKey,
        String organizationCode,
        @DefaultValue("./data/identite-box.json") Path identityFile,
        @DefaultValue("5m") Duration syncInterval,
        String identityPassphrase,
        String identityPassphraseFile,
        @DefaultValue("false") boolean identityTpm,
        String identityTpmPcrs,
        String enrollmentCode) {

    /** Constructeur utilisé pour lier la configuration. */
    @ConstructorBinding
    public DirectoryProperties {
    }

    /** Annuaire sans phrase de passe pour l'identité (tests). */
    public DirectoryProperties(URI url, Path organizationKey, String organizationCode, Path identityFile,
                               Duration syncInterval) {
        this(url, organizationKey, organizationCode, identityFile, syncInterval, null, null, false, null,
                null);
    }

    /** Annuaire sans TPM (tests). */
    public DirectoryProperties(URI url, Path organizationKey, String organizationCode, Path identityFile,
                               Duration syncInterval, String identityPassphrase, String identityPassphraseFile) {
        this(url, organizationKey, organizationCode, identityFile, syncInterval, identityPassphrase,
                identityPassphraseFile, false, null, null);
    }

    /**
     * Phrase de passe de l'identité ({@code null} : aucune).
     *
     * @throws IllegalStateException si son fichier est vide : la clé de la box serait écrite en clair
     */
    char[] passphrase() throws IOException {
        if (identityPassphraseFile != null && !identityPassphraseFile.isBlank()) {
            String content = Files.readString(Path.of(identityPassphraseFile)).strip();
            if (content.isEmpty() && !identityTpm) {
                throw new IllegalStateException("Fichier de phrase de passe vide : " + identityPassphraseFile
                        + " (IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE)");
            }
            return content.isEmpty() ? null : content.toCharArray();
        }
        return identityPassphrase == null || identityPassphrase.isEmpty() ? null : identityPassphrase.toCharArray();
    }
}
