package com.imagunity.scenarios;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Organization;
import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Responsable de l'organisation : sa paire de clés signe les entrées d'annuaire (enrôlement, renouvellement,
 * révocation) et la configuration centrale des box, qu'il publie dans le service d'annuaire.
 */
final class Responsible {

    /** Mot de passe de publication du responsable. */
    static final String PASSWORD = "depot-scenario";

    private final HybridKeyPair keys = HybridKeyPair.generate();
    private final Organization organization = new Organization("chu-scenarios", keys);
    /** Dernière entrée publiée de chaque box. */
    private final Map<UUID, SignedDocument> entries = new HashMap<>();
    /** Numéro de la dernière configuration centrale publiée (croissant pour l'organisation). */
    private long configurationSequence;
    private URI directoryUrl;

    /** Service d'annuaire où publier. */
    void publishTo(URI directoryUrl) {
        this.directoryUrl = directoryUrl;
    }

    void writePublicKey(Path file) throws IOException {
        OrganizationPublicKey.write(file, organization.id(), organization.publicKey());
    }

    /** Code court de la clé de l'organisation. */
    String code() {
        return organization.publicKey().shortCode();
    }

    /** Fait signer par le responsable, puis publie, l'entrée d'annuaire de la box (enrôlement ou réémission). */
    void enroll(Box box) {
        enroll(box, Duration.ofDays(30));
    }

    /** Comme {@link #enroll(Box)}, pour une entrée valable encore {@code remaining} à partir de maintenant. */
    void enroll(Box box, Duration remaining) {
        SignedDocument request = Waits.awaitValue(() -> {
            SignedDocument r = SignedDocument.fromJson(box.console.get("/api/v1/directory/enrollment-request?name="
                    + box.spec.name()).body());
            // La demande porte l'adresse de la file de réception de la box sur le relais : attendre qu'elle y soit.
            return EnrollmentRequest.verify(r).transport().isEmpty() ? null : r;
        }, "demande d'enrôlement de " + box.spec.name() + " avec son adresse IU-T");
        // Entrée valable depuis une minute : les horloges du banc n'ont pas à être exactement d'accord.
        SignedDocument entry = organization.enroll(request, Instant.now().minusSeconds(60),
                remaining.plusSeconds(60), 1);
        publish(entry);
        entries.put(box.boxId(), entry);
    }

    /** Vrai si la box a une entrée dans l'annuaire. */
    boolean enrolled(Box box) {
        return entries.containsKey(box.boxId());
    }

    /** Renouvelle l'entrée de la box (mêmes clés et adresses, numéro suivant), valable encore {@code remaining}. */
    void renew(Box box, Duration remaining) {
        SignedDocument renewed = organization.renew(entries.get(box.boxId()), Instant.now(), remaining);
        publish(renewed);
        entries.put(box.boxId(), renewed);
    }

    /** Révoque la box dans l'annuaire (entrée de révocation signée par le responsable, numéro suivant). */
    void revoke(Box box, String reason) {
        SignedDocument revocation = organization.revoke(entries.get(box.boxId()), Instant.now(), reason);
        publish(revocation);
        entries.put(box.boxId(), revocation);
    }

    /** Signe et publie la configuration centrale d'une box ; rend son numéro. */
    long configure(Box box, CentralConfiguration.Dicom dicom, CentralConfiguration.History history) {
        CentralConfiguration document = CentralConfiguration.draft(organization.id(),
                CentralConfiguration.Target.of(List.of(box.boxId())), ++configurationSequence, Instant.now(),
                "banc de scénarios", "configuration de " + box.spec.name(), null, null, dicom,
                history);
        publish("/directory/v1/configurations", document.sign(keys));
        return configurationSequence;
    }

    private void publish(SignedDocument document) {
        publish("/directory/v1/entries", document);
    }

    private void publish(String path, SignedDocument document) {
        HttpResponse<String> response = Http.send(HttpRequest.newBuilder(directoryUrl.resolve(path))
                .header("Authorization", Http.basic("responsable:" + PASSWORD))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(document.toJson())));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Publication refusée par l'annuaire : " + response.statusCode() + " "
                    + response.body());
        }
    }
}
