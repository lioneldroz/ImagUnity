package com.imagunity.directoryserver.configuration;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directoryserver.common.Deposits;
import com.imagunity.rules.RuleSet;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * API de la page d'administration (compte du responsable).
 *
 * <pre>
 * GET  /admin/api/state                     box, versions appliquées, documents publiés
 * POST /admin/api/draft                     brouillon à signer (règles vérifiées)
 * POST /admin/api/trial                     essai des règles sur un en-tête synthétique
 * POST /admin/api/publish                   dépôt d'un document signé
 * </pre>
 */
@RestController
class AdminController {

    /** Essai : règles du brouillon et en-tête. */
    record TrialRequest(AdminService.DraftRequest draft, Map<String, String> header) {
    }

    private final AdminService admin;
    private final ConfigurationService configurations;

    AdminController(AdminService admin, ConfigurationService configurations) {
        this.admin = admin;
        this.configurations = configurations;
    }

    @GetMapping("/admin/api/state")
    AdminService.State state() {
        return admin.state();
    }

    @PostMapping(path = "/admin/api/draft", consumes = MediaType.APPLICATION_JSON_VALUE)
    CentralConfiguration draft(@RequestBody AdminService.DraftRequest request) {
        return admin.draft(request);
    }

    @PostMapping(path = "/admin/api/trial", consumes = MediaType.APPLICATION_JSON_VALUE)
    RuleSet.Trial trial(@RequestBody TrialRequest request) {
        return admin.trial(request.draft(), request.header() == null ? Map.of() : request.header());
    }

    @PostMapping(path = "/admin/api/publish", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> publishFromInterface(@RequestBody String body) {
        return Deposits.answer(configurations.publish(Deposits.document(body)));
    }
}
