package com.imagunity.config.directory;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.TpmSeal;
import com.imagunity.orchestration.BoxIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fichiers de l'identité de la box : ses clés de signature, et à côté son identifiant ({@code .id}) et ses clés de
 * chiffrement ({@code .chiffrement}). Créés au premier démarrage, puis relus ; les clés sont chiffrées par une phrase de
 * passe ou par un secret scellé dans le TPM.
 */
final class BoxIdentityFiles {

    private static final Logger LOG = LoggerFactory.getLogger(BoxIdentityFiles.class);

    private final Path keysFile;
    private final Path idFile;
    private final Path encryptionFile;

    BoxIdentityFiles(Path keysFile) {
        this.keysFile = keysFile;
        this.idFile = Path.of(keysFile + ".id");
        this.encryptionFile = Path.of(keysFile + ".chiffrement");
    }

    /**
     * Identité de la box protégée par un secret scellé dans son TPM : secret tiré et scellé au premier démarrage, puis
     * descellé à chaque démarrage. Des clés existantes (en clair, ou chiffrées par la phrase de passe {@code previous})
     * sont chiffrées sur place par ce secret ; la phrase de passe ne sert alors plus.
     *
     * @throws IllegalStateException si le TPM refuse de desceller le secret, ou si des clés chiffrées par une autre
     *                               phrase de passe ne peuvent pas être migrées
     */
    BoxIdentity loadOrCreate(char[] previous, TpmSeal tpm) throws IOException {
        char[] secret = tpm.exists() ? unseal(tpm) : sealNew(tpm);
        migrateToTpm(keysFile, previous, secret, KeyFiles::readPrivate);
        migrateToTpm(encryptionFile, previous, secret, KeyFiles::readEncryptionPrivate);
        BoxIdentity identity = loadOrCreate(secret);
        LOG.info("Clés de la box protégées par le TPM");
        return identity;
    }

    private static char[] unseal(TpmSeal tpm) {
        try {
            return new String(tpm.unseal(), StandardCharsets.UTF_8).strip().toCharArray();
        } catch (IOException e) {
            throw new IllegalStateException("Le TPM refuse de desceller le secret des clés de la box (autre TPM, "
                    + "ou état de démarrage modifié) : " + e.getMessage(), e);
        }
    }

    private static char[] sealNew(TpmSeal tpm) throws IOException {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String secret = Base64.getEncoder().encodeToString(random);
        tpm.seal(secret.getBytes(StandardCharsets.UTF_8));
        LOG.info("Secret des clés de la box tiré et scellé dans le TPM");
        return secret.toCharArray();
    }

    /** Lecture d'un fichier de clés avec sa phrase de passe ({@code null} : clés en clair). */
    @FunctionalInterface
    private interface KeyReader<K> {
        K read(Path file, char[] passphrase) throws IOException;
    }

    /** Chiffre par le secret du TPM des clés en clair, ou chiffrées par la phrase de passe précédente. */
    private static void migrateToTpm(Path file, char[] previous, char[] secret, KeyReader<?> reader)
            throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        if (!KeyFiles.isProtected(file)) {
            KeyFiles.reprotect(file, null, secret);
            LOG.info("Clés {} désormais protégées par le TPM", file.getFileName());
            return;
        }
        try {
            reader.read(file, secret);
            return; // déjà sous le secret du TPM
        } catch (DirectoryException e) {
            if (previous == null) {
                throw new IllegalStateException("Clés " + file.getFileName() + " chiffrées par une phrase de passe : "
                        + "la fournir une dernière fois (IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE) pour les "
                        + "placer sous la protection du TPM", e);
            }
        }
        KeyFiles.reprotect(file, previous, secret);
        LOG.warn("Clés {} désormais protégées par le TPM : la phrase de passe précédente ne sert plus, son secret "
                + "peut être retiré de la configuration", file.getFileName());
    }

    /**
     * Identité de la box : créée au premier démarrage (chiffrée si une phrase de passe est fournie), puis relue. Une
     * identité en clair est chiffrée sur place dès qu'une phrase de passe est fournie.
     *
     * @param passphrase phrase de passe, ou {@code null} : clés en clair
     * @throws IllegalStateException si l'identité est protégée et qu'aucune phrase de passe n'est fournie
     */
    BoxIdentity loadOrCreate(char[] passphrase) throws IOException {
        return Files.exists(keysFile) ? load(passphrase) : create(passphrase);
    }

    private BoxIdentity load(char[] passphrase) throws IOException {
        if (!Files.exists(idFile)) {
            throw new IllegalStateException("Identifiant de la box absent (" + idFile + ") à côté de ses clés : "
                    + "le restaurer depuis une sauvegarde (il figure aussi dans l'entrée d'annuaire de la box)");
        }
        HybridKeyPair keys = readKeys(passphrase);
        UUID boxId = readId();
        HybridKemKeyPair encryption;
        if (Files.exists(encryptionFile)) {
            encryption = readEncryption(passphrase);
        } else {
            encryption = HybridKemKeyPair.generate();
            KeyFiles.writeEncryptionPrivate(encryptionFile, encryption, passphrase);
            LOG.warn("Clés de chiffrement de la box créées : faire réémettre son entrée d'annuaire par le "
                    + "responsable, à partir d'une nouvelle demande d'enrôlement (console, onglet Annuaire)");
        }
        BoxIdentity identity = new BoxIdentity(boxId, keys, encryption);
        LOG.info("Identité de la box {} ({})", identity.boxId(), identity.keys().publicKey().shortCode());
        return identity;
    }

    /**
     * L'identifiant d'abord, puis les clés, chaque fichier écrit d'un coup. Après un arrêt pendant la création, on repart
     * de l'identifiant déjà écrit (la box n'a pas encore pu être enrôlée sans ses clés).
     */
    private BoxIdentity create(char[] passphrase) throws IOException {
        UUID boxId;
        if (Files.exists(idFile)) {
            boxId = readId();
            setAsideEncryptionKeys();
        } else {
            boxId = UUID.randomUUID();
            Files.createDirectories(idFile.toAbsolutePath().getParent());
            KeyFiles.writeNew(idFile, boxId.toString());
        }
        BoxIdentity identity = new BoxIdentity(boxId, HybridKeyPair.generate(), HybridKemKeyPair.generate());
        KeyFiles.writeEncryptionPrivate(encryptionFile, identity.encryption(), passphrase);
        KeyFiles.writePrivate(keysFile, identity.keys(), passphrase);
        if (passphrase == null) {
            warnUnprotected();
        }
        LOG.info("Identité de la box créée : {} ({}) — à faire enrôler par le responsable", identity.boxId(),
                identity.keys().publicKey().shortCode());
        return identity;
    }

    private UUID readId() throws IOException {
        return UUID.fromString(Files.readString(idFile, StandardCharsets.UTF_8).strip());
    }

    /**
     * Met de côté des clés de chiffrement trouvées sans la clé de signature : création interrompue, ou clé de signature
     * perdue. Dans ce second cas, une sauvegarde peut la rendre, et ces clés resservent alors.
     */
    private void setAsideEncryptionKeys() throws IOException {
        if (!Files.exists(encryptionFile)) {
            return;
        }
        Path kept = Path.of(encryptionFile + ".ancien");
        for (int i = 2; Files.exists(kept); i++) {
            kept = Path.of(encryptionFile + ".ancien-" + i);
        }
        Files.move(encryptionFile, kept);
        LOG.warn("Clé de signature de la box absente ({}) alors que son identifiant existe : nouvelles clés créées, à "
                + "faire enrôler par le responsable. Si une sauvegarde contient cette clé, arrêter la box et la "
                + "restaurer avec les clés de chiffrement mises de côté ({})", keysFile, kept);
    }

    /** Clés de chiffrement de la box, à côté de sa clé de signature. */
    Path encryptionFile() {
        return encryptionFile;
    }

    private HybridKeyPair readKeys(char[] passphrase) throws IOException {
        boolean protectedKey = KeyFiles.isProtected(keysFile);
        if (protectedKey && passphrase == null) {
            throw new IllegalStateException("Identité de la box protégée par phrase de passe : la fournir par "
                    + "IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE (ou ..._PASSPHRASE)");
        }
        if (!protectedKey && passphrase != null) {
            KeyFiles.protect(keysFile, passphrase);
            LOG.info("Identité de la box désormais protégée par phrase de passe");
        } else if (!protectedKey) {
            warnUnprotected();
        }
        return KeyFiles.readPrivate(keysFile, passphrase);
    }

    private HybridKemKeyPair readEncryption(char[] passphrase) throws IOException {
        if (!KeyFiles.isProtected(encryptionFile) && passphrase != null) {
            KeyFiles.protect(encryptionFile, passphrase);
            LOG.info("Clés de chiffrement de la box désormais protégées par phrase de passe");
        }
        return KeyFiles.readEncryptionPrivate(encryptionFile, passphrase);
    }

    private static void warnUnprotected() {
        LOG.warn("Clé de la box NON protégée par phrase de passe : fournir "
                + "IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE");
    }
}
