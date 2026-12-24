package com.imagunity.directory;

import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.Suite;
import com.imagunity.crypto.TrustException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Clé publique d'une organisation, à installer dans les box après vérification de son empreinte courte (fichier
 * {@code .pub.json}).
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

    public static void write(Path file, String organization, HybridPublicKey key) throws IOException {
        Files.writeString(file, Json.write(new OrganizationPublicKey(Suite.ID, organization, key.encoded(),
                key.shortCode())), StandardCharsets.UTF_8);
    }

    public static OrganizationPublicKey read(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    /**
     * Clé du responsable, épinglée : son empreinte doit être celle confirmée hors bande. Un fichier remplacé en chemin,
     * ou celui d'une autre organisation, se voit dès le démarrage.
     *
     * @param code     empreinte courte confirmée
     * @param variable réglage où la recopier, pour le message
     * @throws IllegalStateException si l'empreinte n'est pas celle de la clé installée
     */
    public static OrganizationPublicKey readPinned(Path file, String code, String variable) throws IOException {
        OrganizationPublicKey key = read(file);
        if (!key.key().hasShortCode(code)) {
            throw new IllegalStateException("Empreinte du responsable non confirmée : la clé installée (" + file
                    + ", organisation « " + key.organization() + " ») a l'empreinte " + key.key().shortCode()
                    + " ; après l'avoir vérifiée hors bande avec le responsable, la recopier dans " + variable);
        }
        return key;
    }

    /**
     * Clé lue depuis le contenu d'un fichier {@code .pub.json} (collé dans l'interface locale).
     *
     * @throws TrustException ou IllegalArgumentException si le contenu est illisible ou invalide
     */
    public static OrganizationPublicKey parse(String json) {
        OrganizationPublicKey key = Json.read(json, OrganizationPublicKey.class, "Clé publique d'organisation");
        Suite.require(key.suite());
        Organization.requireValidId(key.organization());
        key.key();
        return key;
    }
}
