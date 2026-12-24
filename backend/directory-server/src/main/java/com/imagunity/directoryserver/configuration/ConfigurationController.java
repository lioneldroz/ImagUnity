package com.imagunity.directoryserver.configuration;

import com.imagunity.directory.OrganizationPublicKey;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.Deposits;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Configuration centralisée.
 *
 * <pre>
 * GET  /directory/v1/configurations           documents publiés (lecture libre : signés, sans donnée de patient)
 * POST /directory/v1/configurations           dépôt d'un document signé (compte du responsable)
 * POST /directory/v1/configurations/reports   compte rendu d'une box (signé par la box)
 * </pre>
 */
@RestController
class ConfigurationController {

    /** Réponse de {@code GET /configurations}. */
    record DocumentsView(String organization, List<SignedDocument> configurations) {
    }

    private final ConfigurationService service;
    private final String organization;

    ConfigurationController(ConfigurationService service,
                            OrganizationPublicKey organizationKey) {
        this.service = service;
        this.organization = organizationKey.organization();
    }

    @GetMapping("/directory/v1/configurations")
    DocumentsView configurations() {
        return new DocumentsView(organization, service.documents());
    }

    @PostMapping(path = "/directory/v1/configurations", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> publish(@RequestBody String body) {
        return Deposits.answer(service.publish(Deposits.document(body)));
    }

    /** Plus long compte rendu admis ; lu avec cette limite, avant toute vérification (l'appel est public). */
    static final int MAX_REPORT = 64 * 1024;

    /** Dernier compte rendu signé d'une box (compte du responsable) : 404 s'il n'y en a pas. */
    @GetMapping(path = "/directory/v1/configurations/reports/{boxId}", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> reportDocument(@PathVariable UUID boxId) {
        return service.reportDocument(boxId).map(d -> ResponseEntity.ok(d.toJson()))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping(path = "/directory/v1/configurations/reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> report(HttpServletRequest request) throws IOException {
        return Deposits.answer(service.report(Deposits.document(Deposits.read(request, MAX_REPORT,
                "Compte rendu trop long"))));
    }
}
