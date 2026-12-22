package com.imagunity.directory.admin;

import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKemKeyPair;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.KeyProtection;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Commandes des clés : création, empreinte, demande d'enrôlement d'une box, protection par phrase de passe. */
final class KeyCommands extends AdminCommand {

    KeyCommands(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    int createOrganization() throws IOException {
        String organization = Organization.requireValidId(require("organisation"));
        Path keys = Path.of(require("cles"));
        HybridKeyPair pair = HybridKeyPair.generate();
        char[] passphrase = newPassphrase(AdminTool.ORGANIZATION_PASSPHRASE,
                "Phrase de passe de la clé du responsable");
        KeyFiles.writePrivate(keys, pair, passphrase);
        Path publicFile = Path.of(keys + ".pub.json");
        KeyFiles.writeOrganizationPublic(publicFile, organization, pair.publicKey());
        out.println("Clé du responsable de « " + organization + " » créée : " + keys + " (à garder hors ligne"
                + (passphrase == null ? ", NON protégée" : ", protégée par phrase de passe") + ")");
        out.println("Clé publique, à installer dans les box : " + publicFile);
        out.println("Empreinte à communiquer hors bande : " + pair.publicKey().shortCode());
        return 0;
    }

    /** Fichier des clés de chiffrement d'une box, à côté de sa clé de signature. */
    static Path encryptionFileOf(Path keysFile) {
        return Path.of(keysFile + ".chiffrement");
    }

    int fingerprint() throws IOException {
        KeyFiles.OrganizationPublicKey key = KeyFiles.readOrganizationPublic(Path.of(require("cle-publique")));
        out.println("Organisation « " + key.organization() + " » : " + key.key().shortCode());
        return 0;
    }

    int boxRequest() throws IOException {
        Path keysFile = Path.of(require("cles"));
        Path encryptionFile = encryptionFileOf(keysFile);
        HybridKeyPair keys;
        HybridKemKeyPair encryption;
        if (Files.exists(keysFile)) {
            char[] passphrase = null;
            if (KeyFiles.isProtected(keysFile)) {
                passphrase = passphrase(AdminTool.BOX_PASSPHRASE, "Phrase de passe de la clé de la box", false);
                if (passphrase == null) {
                    throw new MissingOptionException("Clé protégée : phrase de passe dans "
                            + AdminTool.BOX_PASSPHRASE
                            + " ou saisie au terminal");
                }
            } else {
                warnClear(keysFile);
            }
            keys = KeyFiles.readPrivate(keysFile, passphrase);
            if (Files.exists(encryptionFile)) {
                encryption = KeyFiles.readEncryptionPrivate(encryptionFile, passphrase);
            } else {
                encryption = HybridKemKeyPair.generate();
                KeyFiles.writeEncryptionPrivate(encryptionFile, encryption, passphrase);
                out.println("Clés de chiffrement de la box créées : " + encryptionFile);
            }
        } else {
            keys = HybridKeyPair.generate();
            encryption = HybridKemKeyPair.generate();
            char[] passphrase = newPassphrase(AdminTool.BOX_PASSPHRASE, "Phrase de passe de la clé de la box");
            KeyFiles.writePrivate(keysFile, keys, passphrase);
            KeyFiles.writeEncryptionPrivate(encryptionFile, encryption, passphrase);
            out.println("Identité de la box créée : " + keysFile + " (chiffrement : " + encryptionFile + ")");
        }
        Map<String, String> transport = new LinkedHashMap<>();
        if (options.containsKey("iu")) {
            transport.put("iu", options.get("iu"));
        }
        SignedDocument request = EnrollmentRequest.create(keys, encryption.publicKey(),
                UUID.fromString(require("box-id")),
                require("nom"), transport, clock.instant());
        write(Path.of(require("sortie")), request);
        out.println("Demande d'enrôlement écrite. Empreinte de la box : " + keys.publicKey().shortCode());
        return 0;
    }

    int protect() throws IOException {
        Path keys = Path.of(require("cles"));
        boolean box = options.containsKey("box");
        char[] passphrase = passphrase(box ? AdminTool.BOX_PASSPHRASE : AdminTool.ORGANIZATION_PASSPHRASE,
                "Nouvelle phrase de passe", true);
        if (passphrase == null) {
            throw new MissingOptionException("Phrase de passe manquante : " + (box ? AdminTool.BOX_PASSPHRASE
                    : AdminTool.ORGANIZATION_PASSPHRASE) + " ou saisie au terminal");
        }
        KeyFiles.protect(keys, passphrase);
        out.println("Clé protégée par phrase de passe : " + keys);
        Path encryption = encryptionFileOf(keys);
        if (box && Files.exists(encryption) && !KeyFiles.isProtected(encryption)) {
            KeyFiles.protect(encryption, passphrase);
            out.println("Clés de chiffrement protégées par la même phrase de passe : " + encryption);
        }
        return 0;
    }

    /** Phrase de passe d'une nouvelle clé ; {@code null} seulement avec {@code --sans-phrase}. */
    private char[] newPassphrase(String variable, String label) {
        if (options.containsKey("sans-phrase")) {
            err.println("Attention : clé créée sans phrase de passe (déconseillé)");
            return null;
        }
        char[] passphrase = passphrase(variable, label, true);
        if (passphrase == null) {
            throw new MissingOptionException("Phrase de passe requise : " + variable
                    + ", saisie au terminal, ou --sans-phrase (déconseillé)");
        }
        KeyProtection.requireStrong(passphrase);
        return passphrase;
    }
}
