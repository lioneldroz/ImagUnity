package com.imagunity.directory;

import com.imagunity.directory.LocalInterface.Refusal;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * Ce que partagent les onglets de {@link LocalInterface} : la clé de l'organisation, gardée au plus {@link #KEEP} sans
 * usage, l'annuaire publié et le dépôt d'un document signé.
 */
final class InterfaceSession {

    /** Durée sans usage après laquelle la clé gardée en mémoire est oubliée. */
    static final Duration KEEP = Duration.ofMinutes(15);

    private final Path keys;
    private final DirectoryCalls calls;
    private final Clock clock;
    private final char[] environmentPassphrase;
    private volatile KeyFiles.OrganizationPublicKey publicKey;
    private Organization kept;
    private Instant keptUntil = Instant.MIN;

    /** @param environmentPassphrase phrase de passe donnée par l'environnement, ou {@code null} */
    InterfaceSession(Path keys, DirectoryCalls calls, Clock clock, char[] environmentPassphrase) throws IOException {
        this.keys = keys;
        this.calls = calls;
        this.clock = clock;
        this.environmentPassphrase = environmentPassphrase;
        Path publicFile = LocalInterface.publicFile(keys);
        if (Files.exists(keys) != Files.exists(publicFile)) {
            throw new DirectoryException("Clé de l'organisation incomplète : " + (Files.exists(keys)
                    ? publicFile : keys) + " manquant (restaurer la sauvegarde des deux fichiers)");
        }
        this.publicKey = Files.exists(publicFile) ? KeyFiles.readOrganizationPublic(publicFile) : null;
    }

    /** Clé publique de l'organisation ; {@code null} tant qu'elle n'est pas créée (onglet « Démarrage »). */
    KeyFiles.OrganizationPublicKey publicKey() {
        return publicKey;
    }

    /** L'organisation vient d'être créée : lit sa clé publique. */
    void created() throws IOException {
        publicKey = KeyFiles.readOrganizationPublic(LocalInterface.publicFile(keys));
    }

    PublishedDirectory directory() {
        return new PublishedDirectory(calls, publicKey.organization(), publicKey.key(), clock);
    }

    /**
     * Dépose un document signé dans l'annuaire.
     *
     * @param what ce qui est déposé, dans le message de refus
     */
    void publish(String path, SignedDocument document, String what) throws IOException {
        HttpResponse<String> response = calls.post(path, document);
        if (!DirectoryCalls.accepted(response)) {
            throw new Refusal(502, what + " refusée par l'annuaire (HTTP " + response.statusCode() + ") : "
                    + response.body());
        }
    }

    /** Réponse d'une action signée : son message, et l'état de la phrase de passe. */
    Map<String, Object> answer(String message) throws IOException {
        return Map.of("message", message, "phrase", phraseState());
    }

    /** {@code inutile} (clé en clair), {@code environnement}, {@code gardee} ou {@code requise}. */
    String phraseState() throws IOException {
        if (!KeyFiles.isProtected(keys)) {
            return "inutile";
        }
        if (environmentPassphrase != null) {
            return "environnement";
        }
        return keptKey().isPresent() ? "gardee" : "requise";
    }

    private Optional<Organization> keptKey() {
        if (kept != null && clock.instant().isBefore(keptUntil)) {
            return Optional.of(kept);
        }
        kept = null;
        return Optional.empty();
    }

    void forget() {
        kept = null;
        keptUntil = Instant.MIN;
    }

    /**
     * Clé de l'organisation, pour signer : gardée, ou déchiffrée avec la phrase saisie dans la page ({@code phrase} ;
     * celle de l'environnement sinon), et alors gardée si la page le demande ({@code garder}).
     */
    Organization signer(JsonNode body) throws IOException {
        String typed = body.path("phrase").asString("");
        Optional<Organization> already = keptKey();
        if (already.isPresent()) {
            keptUntil = clock.instant().plus(KEEP);
            return already.get();
        }
        HybridKeyPair pair;
        if (!KeyFiles.isProtected(keys)) {
            pair = KeyFiles.readPrivate(keys);
        } else {
            char[] passphrase = !typed.isEmpty() ? typed.toCharArray()
                    : environmentPassphrase == null ? null : environmentPassphrase.clone();
            if (passphrase == null) {
                throw new Refusal(422, "Phrase de passe de la clé du responsable requise");
            }
            try {
                pair = KeyFiles.readPrivate(keys, passphrase);
            } catch (DirectoryException e) {
                throw new Refusal(403, e.getMessage());
            } finally {
                Arrays.fill(passphrase, '\0');
            }
        }
        if (!pair.publicKey().fingerprint().equals(publicKey.key().fingerprint())) {
            throw new Refusal(422, "La clé privée ne correspond pas à la clé publique de l'organisation");
        }
        Organization organization = new Organization(publicKey.organization(), pair);
        if (body.path("garder").asBoolean(false)) {
            kept = organization;
            keptUntil = clock.instant().plus(KEEP);
        }
        return organization;
    }
}
