package com.imagunity.directoryserver.federation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.Deposits;
import java.util.List;
import java.util.NoSuchElementException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * API de la fédération.
 *
 * <pre>
 * GET  /directory/v1/recognitions                 reconnaissance courante de chaque partenaire
 * POST /directory/v1/recognitions                 dépôt par le responsable : 201 publiée, 200 déjà publiée,
 *                                                 409 retour en arrière ou conflit, 422 invalide
 * GET  /directory/v1/partners/{empreinte}/entries entrées relayées d'un partenaire dont l'accord est actif (404 sinon) ;
 *                                                 {@code ?since=N} : lecture par différence, avec le curseur suivant
 * GET  /directory/v1/partners/{empreinte}/freshness sa preuve de fraîcheur relayée (404 sinon)
 * GET  /directory/v1/freshness                    preuve de fraîcheur de cet annuaire (404 sans clé de fraîcheur)
 * </pre>
 */
@RestController
@RequestMapping("/directory/v1")
class FederationController {

    /** Réponse de {@code GET /recognitions}. */
    record RecognitionsView(String organization, List<SignedDocument> recognitions) {
    }

    /** Réponse de {@code GET /partners/{empreinte}/entries} ; curseur seulement si {@code since} est demandé. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record EntriesView(String organization, List<SignedDocument> entries, Long cursor) {
    }

    private final RecognitionService recognitions;
    private final PartnerRelay partners;
    private final FreshnessService freshness;
    private final String organization;

    FederationController(RecognitionService recognitions, PartnerRelay partners, FreshnessService freshness,
                         OrganizationPublicKey organizationKey) {
        this.recognitions = recognitions;
        this.partners = partners;
        this.freshness = freshness;
        this.organization = organizationKey.organization();
    }

    @GetMapping(path = "/freshness", produces = MediaType.APPLICATION_JSON_VALUE)
    String freshness() {
        return freshness.current().orElseThrow(() -> new NoSuchElementException(
                "Cet annuaire ne publie pas de preuve de fraîcheur")).toJson();
    }

    @GetMapping(path = "/partners/{partner}/freshness", produces = MediaType.APPLICATION_JSON_VALUE)
    String partnerFreshness(@PathVariable String partner) {
        return partners.freshness(partner).toJson();
    }

    @GetMapping("/recognitions")
    RecognitionsView recognitions() {
        return new RecognitionsView(organization, recognitions.current());
    }

    @PostMapping(path = "/recognitions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> publish(@RequestBody String body) {
        return Deposits.answer(recognitions.publish(Deposits.document(body)));
    }

    @GetMapping("/partners/{partner}/entries")
    EntriesView partnerEntries(@PathVariable String partner,
                               @RequestParam(required = false) Long since) {
        PartnerRelay.Entries entries = partners.entries(partner, since == null ? 0 : Math.max(0, since));
        return new EntriesView(entries.organization(), entries.entries(), since == null ? null : entries.cursor());
    }
}
