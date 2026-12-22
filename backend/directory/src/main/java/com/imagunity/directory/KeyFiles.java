package com.imagunity.directory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.util.Arrays;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Fichiers de clés : clé privée hybride (PKCS#8, droits 600, jamais écrasée) et clé publique d'organisation.
 *
 * <p>La clé privée est chiffrée par phrase de passe ({@link KeyProtection}) ; une clé en clair reste lisible (fichiers
 * antérieurs) et peut être chiffrée sur place ({@link #protect}). Le support matériel (HSM, TPM) attend que ces
 * équipements prennent en charge ML-DSA.
 */
public final class KeyFiles {

    private KeyFiles() {
    }

    /**
     * Clé privée enregistrée : en clair ({@code ed25519Private}, {@code mlDsa65Private}) ou chiffrée par phrase de
     * passe ({@code protection}, champs en clair absents).
     */
    record PrivateKeyFile(String suite, HybridPublicKey.Encoded publicKey, String ed25519Private,
                          String mlDsa65Private, KeyProtection.Sealed protection) {

        /** Sans les clés privées : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "PrivateKeyFile[suite=" + suite + ", publicKey=" + publicKey + ", clés=***]";
        }
    }

    /** Parties privées, chiffrées ensemble quand la clé est protégée. */
    record PrivateParts(String ed25519Private, String mlDsa65Private) {

        /** Sans les clés privées : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "PrivateParts[***]";
        }
    }

    /** Usage inscrit dans un fichier de clés de chiffrement. */
    static final String ENCRYPTION_USAGE = "chiffrement";

    /**
     * Clés privées de chiffrement enregistrées : en clair ({@code x25519Private}, {@code mlKem768Private}) ou chiffrées
     * par phrase de passe ({@code protection}).
     */
    record EncryptionKeyFile(String suite, String usage, HybridKemPublicKey.Encoded publicKey, String x25519Private,
                             String mlKem768Private, KeyProtection.Sealed protection) {

        /** Sans les clés privées : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "EncryptionKeyFile[suite=" + suite + ", publicKey=" + publicKey + ", clés=***]";
        }
    }

    /** Parties privées de chiffrement, chiffrées ensemble quand la clé est protégée. */
    record EncryptionParts(String x25519Private, String mlKem768Private) {

        /** Sans les clés privées : ce texte peut finir dans un journal. */
        @Override
        public String toString() {
            return "EncryptionParts[***]";
        }
    }

    /**
     * Clé publique d'une organisation, à installer dans les box après vérification de son empreinte courte.
     *
     * @param suite        {@code IU1}
     * @param organization organisation
     * @param signingKeys  clé publique du responsable
     * @param shortCode    empreinte courte (rappel ; recalculée à la lecture)
     */
    public record OrganizationPublicKey(String suite, String organization, HybridPublicKey.Encoded signingKeys,
                                        String shortCode) {

        public HybridPublicKey key() {
            return HybridPublicKey.decode(signingKeys);
        }
    }

    /**
     * Enregistre une clé privée dans un nouveau fichier, lisible par son seul propriétaire.
     *
     * @throws FileAlreadyExistsException si le fichier existe : une clé n'est jamais écrasée
     */
    public static void writePrivate(Path file, HybridKeyPair keys) throws IOException {
        writePrivate(file, keys, null);
    }

    /**
     * Enregistre une clé privée dans un nouveau fichier, lisible par son seul propriétaire, chiffrée par cette phrase
     * de passe ({@code null} : en clair, déconseillé).
     *
     * @throws FileAlreadyExistsException si le fichier existe : une clé n'est jamais écrasée
     * @throws IllegalArgumentException   si la phrase de passe est trop courte
     */
    public static void writePrivate(Path file, HybridKeyPair keys, char[] passphrase) throws IOException {
        writeNewWithParent(file, content(keys, passphrase));
    }

    /** Vrai si ce fichier de clés privées (signature ou chiffrement) est chiffré par phrase de passe. */
    public static boolean isProtected(Path file) throws IOException {
        try {
            JsonNode protection = Json.MAPPER.readTree(Files.readString(file,
                    StandardCharsets.UTF_8)).path("protection");
            return !protection.isMissingNode() && !protection.isNull();
        } catch (JacksonException e) {
            throw new DirectoryException("Fichier de clé privée illisible : " + e.getOriginalMessage(), e);
        }
    }

    /**
     * Chiffre par phrase de passe des clés privées (signature ou chiffrement) enregistrées en clair ; le fichier est
     * remplacé d'un coup.
     *
     * @throws DirectoryException si la clé est déjà protégée
     */
    public static void protect(Path file, char[] passphrase) throws IOException {
        if (isProtected(file)) {
            throw new DirectoryException("Clé déjà protégée par une phrase de passe : " + file);
        }
        reprotect(file, null, passphrase);
    }

    /**
     * Change la phrase de passe de clés privées (signature ou chiffrement) ; le fichier est remplacé d'un coup.
     *
     * @param current phrase de passe actuelle ({@code null} : clés en clair)
     * @param next    nouvelle phrase de passe ({@code null} : en clair, déconseillé)
     * @throws DirectoryException si la phrase de passe actuelle est incorrecte
     */
    public static void reprotect(Path file, char[] current, char[] next) throws IOException {
        String content = isEncryptionFile(file) ? encryptionContent(readEncryptionPrivate(file, current), next)
                : content(readPrivate(file, current), next);
        replace(file, content);
    }

    private static boolean isEncryptionFile(Path file) throws IOException {
        return ENCRYPTION_USAGE.equals(Json.MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8))
                .path("usage").asString(""));
    }

    /**
     * Enregistre des clés privées de chiffrement dans un nouveau fichier, lisible par son seul propriétaire, chiffré
     * par cette phrase de passe ({@code null} : en clair, déconseillé).
     *
     * @throws FileAlreadyExistsException si le fichier existe : une clé n'est jamais écrasée
     */
    public static void writeEncryptionPrivate(Path file, HybridKemKeyPair keys, char[] passphrase)
            throws IOException {
        writeNewWithParent(file, encryptionContent(keys, passphrase));
    }

    /**
     * Lit des clés privées de chiffrement, protégées ou non (la phrase de passe est ignorée pour des clés en clair).
     *
     * @throws DirectoryException si la phrase de passe manque ou est incorrecte, ou si le fichier est altéré
     */
    public static HybridKemKeyPair readEncryptionPrivate(Path file, char[] passphrase) throws IOException {
        EncryptionKeyFile content = Json.read(Files.readString(file, StandardCharsets.UTF_8), EncryptionKeyFile.class,
                "Fichier de clés de chiffrement");
        Suite.require(content.suite());
        if (!ENCRYPTION_USAGE.equals(content.usage())) {
            throw new DirectoryException("Fichier de clés de chiffrement d'usage inattendu : " + content.usage());
        }
        HybridKemPublicKey publicKey = HybridKemPublicKey.decode(content.publicKey());
        EncryptionParts parts = content.protection() == null
                ? new EncryptionParts(content.x25519Private(), content.mlKem768Private())
                : open(content.protection(), passphrase, publicKey.fingerprint(), EncryptionParts.class, "Clés de chiffrement");
        return new HybridKemKeyPair(
                new KeyPair(publicKey.x25519(), KeyEncoding.privateKey(Suite.X25519, parts.x25519Private())),
                new KeyPair(publicKey.mlKem768(), KeyEncoding.privateKey(Suite.ML_KEM_768, parts.mlKem768Private())));
    }

    private static String encryptionContent(HybridKemKeyPair keys, char[] passphrase) {
        EncryptionParts parts = new EncryptionParts(KeyEncoding.text(keys.x25519().getPrivate()),
                KeyEncoding.text(keys.mlKem768().getPrivate()));
        KeyProtection.Sealed sealed = seal(parts, passphrase, keys.publicKey().fingerprint());
        return Json.write(sealed == null
                ? new EncryptionKeyFile(Suite.ID, ENCRYPTION_USAGE, keys.publicKey().encoded(), parts.x25519Private(),
                        parts.mlKem768Private(), null)
                : new EncryptionKeyFile(Suite.ID, ENCRYPTION_USAGE, keys.publicKey().encoded(), null, null, sealed));
    }

    private static String content(HybridKeyPair keys, char[] passphrase) {
        PrivateParts parts = new PrivateParts(KeyEncoding.text(keys.ed25519().getPrivate()),
                KeyEncoding.text(keys.mlDsa65().getPrivate()));
        KeyProtection.Sealed sealed = seal(parts, passphrase, keys.publicKey().fingerprint());
        return Json.write(sealed == null
                ? new PrivateKeyFile(Suite.ID, keys.publicKey().encoded(), parts.ed25519Private(),
                        parts.mlDsa65Private(), null)
                : new PrivateKeyFile(Suite.ID, keys.publicKey().encoded(), null, null, sealed));
    }

    /** Parties privées chiffrées par cette phrase de passe ; {@code null} sans phrase de passe : à garder en clair. */
    private static KeyProtection.Sealed seal(Object parts, char[] passphrase, String fingerprint) {
        if (passphrase == null) {
            return null;
        }
        byte[] secret = Json.write(parts).getBytes(StandardCharsets.UTF_8);
        try {
            return KeyProtection.seal(secret, passphrase, fingerprint);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static <T> T open(KeyProtection.Sealed sealed, char[] passphrase, String fingerprint, Class<T> type,
                              String what) {
        byte[] secret = KeyProtection.open(sealed, passphrase, fingerprint);
        try {
            return Json.read(new String(secret, StandardCharsets.UTF_8), type, what);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static void writeNewWithParent(Path file, String content) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        writeNew(file, content);
    }

    /**
     * Écrit un nouveau fichier d'un coup : contenu complet dans un fichier temporaire, puis lien vers le nom définitif.
     * Un arrêt en cours d'écriture ne laisse jamais un fichier de clés vide ou tronqué sous son nom.
     *
     * @throws FileAlreadyExistsException si le fichier existe
     */
    public static void writeNew(Path file, String content) throws IOException {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(file.toString());
        }
        Path temporary = file.resolveSibling(file.getFileName() + ".nouveau");
        Files.deleteIfExists(temporary);
        createOwnerOnly(temporary);
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.createLink(file, temporary); // échoue si le fichier existe : jamais écrasé
            } catch (UnsupportedOperationException e) {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Remplace le contenu d'un fichier d'un coup (fichier temporaire lisible par son seul propriétaire, puis renommage). */
    public static void replace(Path file, String content) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".nouveau");
        Files.deleteIfExists(temporary);
        createOwnerOnly(temporary);
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void createOwnerOnly(Path file) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
        }
    }

    /** Lit une clé privée en clair ; une clé protégée demande {@link #readPrivate(Path, char[])}. */
    public static HybridKeyPair readPrivate(Path file) throws IOException {
        return readPrivate(file, null);
    }

    /**
     * Lit une clé privée, protégée ou non (la phrase de passe est ignorée pour une clé en clair).
     *
     * @throws DirectoryException si la phrase de passe manque ou est incorrecte, ou si le fichier est altéré
     */
    public static HybridKeyPair readPrivate(Path file, char[] passphrase) throws IOException {
        PrivateKeyFile content = readFile(file);
        HybridPublicKey publicKey = HybridPublicKey.decode(content.publicKey());
        PrivateParts parts = content.protection() == null
                ? new PrivateParts(content.ed25519Private(), content.mlDsa65Private())
                : open(content.protection(), passphrase, publicKey.fingerprint(), PrivateParts.class, "Clé privée");
        return new HybridKeyPair(
                new KeyPair(publicKey.ed25519(), KeyEncoding.privateKey(Suite.ED25519, parts.ed25519Private())),
                new KeyPair(publicKey.mlDsa65(), KeyEncoding.privateKey(Suite.ML_DSA_65, parts.mlDsa65Private())));
    }

    private static PrivateKeyFile readFile(Path file) throws IOException {
        PrivateKeyFile content = Json.read(Files.readString(file, StandardCharsets.UTF_8), PrivateKeyFile.class,
                "Fichier de clé privée");
        Suite.require(content.suite());
        return content;
    }

    public static void writeOrganizationPublic(Path file, String organization, HybridPublicKey key) throws IOException {
        Files.writeString(file, Json.write(new OrganizationPublicKey(Suite.ID, organization, key.encoded(),
                key.shortCode())), StandardCharsets.UTF_8);
    }

    public static OrganizationPublicKey readOrganizationPublic(Path file) throws IOException {
        return parseOrganizationPublic(Files.readString(file, StandardCharsets.UTF_8));
    }

    /**
     * Clé du responsable, épinglée : son empreinte doit être celle confirmée hors bande. Un fichier remplacé en chemin,
     * ou celui d'une autre organisation, se voit dès le démarrage.
     *
     * @param code     empreinte courte confirmée
     * @param variable réglage où la recopier, pour le message
     * @throws IllegalStateException si l'empreinte n'est pas celle de la clé installée
     */
    public static OrganizationPublicKey readPinnedOrganization(Path file, String code, String variable)
            throws IOException {
        OrganizationPublicKey key = readOrganizationPublic(file);
        if (!key.key().hasShortCode(code)) {
            throw new IllegalStateException("Empreinte du responsable non confirmée : la clé installée (" + file
                    + ", organisation « " + key.organization() + " ») a l'empreinte " + key.key().shortCode()
                    + " ; après l'avoir vérifiée hors bande avec le responsable, la recopier dans " + variable);
        }
        return key;
    }

    /**
     * Clé publique d'organisation lue depuis le contenu d'un fichier {@code .pub.json} (collé dans l'interface locale).
     *
     * @throws DirectoryException ou IllegalArgumentException si le contenu est illisible ou invalide
     */
    public static OrganizationPublicKey parseOrganizationPublic(String json) {
        OrganizationPublicKey key = Json.read(json, OrganizationPublicKey.class, "Clé publique d'organisation");
        Suite.require(key.suite());
        Organization.requireValidId(key.organization());
        key.key();
        return key;
    }
}
