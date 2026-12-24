package com.imagunity.directory.admin;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.Json;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.TestRequest;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/** Commandes de la configuration centralisée, et essai de connexion d'une box. */
final class ConfigurationCommands extends AdminCommand {

    ConfigurationCommands(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    /**
     * Signe un brouillon de configuration (préparé et vérifié par l'interface d'administration) avec la clé du
     * responsable, après en avoir affiché le contenu.
     */
    int signConfiguration() throws IOException {
        Organization organization = organization();
        CentralConfiguration draft = CentralConfiguration.fromJson(Files.readString(
                Path.of(require("brouillon")), StandardCharsets.UTF_8));
        out.println("Configuration de « " + draft.organization() + " », " + draft.describe());
        out.println("Box visées : " + draft.target().describe());
        if (draft.priority() != null) {
            out.println("Priorité : par défaut " + (draft.priority().defaultPriority() == null ? "5"
                    : draft.priority().defaultPriority()) + " ; règles "
                    + draft.priority().rules().stream().map(r -> r.name() + " (" + r.priority() + ")").toList());
        }
        if (draft.routing() != null) {
            out.println("Routage : règles " + draft.routing().rules().stream().map(r -> r.name() + " → " + r.to())
                    .toList());
        }
        // Le brouillon vient de l'interface d'administration, qui peut être compromise : le responsable relit le
        // document exact qu'il va signer, pas seulement son résumé.
        out.println("Document exact à signer :");
        out.println(JsonMapper.builder().build().readTree(draft.toJson())
                .toPrettyString());
        if (!confirmed("Signer ce document ? Tapez « oui » pour confirmer")) {
            err.println("Signature abandonnée");
            return 1;
        }
        SignedDocument signed = organization.signConfiguration(draft);
        write(Path.of(require("sortie")), signed);
        out.println("Configuration signée : à publier (configuration-publier)");
        return 0;
    }

    int publishConfiguration() throws IOException {
        SignedDocument configuration = read(Path.of(require("configuration")));
        HttpResponse<String> response = post("/directory/v1/configurations", configuration);
        return report(response, "Configuration publiée : les box visées l'appliqueront à leur prochaine lecture",
                "Configuration déjà publiée à l'identique");
    }

    /**
     * « Tester maintenant » en ligne de commande : demande signée à une box d'essayer tout de suite la connexion de ses
     * destinations DICOM ; la box répond par son compte rendu (identifiant de la demande affiché).
     */
    int requestTest() throws IOException {
        Organization organization = organization();
        UUID box = UUID.fromString(require("box-id"));
        SignedDocument request = organization.signTestRequest(box, clock.instant());
        HttpResponse<String> response = post("/directory/v1/test-requests", request);
        if (!DirectoryCalls.accepted(response)) {
            return refused("Demande d'essai", response);
        }
        out.println("Essai de connexion demandé à la box " + box + " : demande "
                + Json.read(request.payload(), TestRequest.class, "Demande d'essai").id());
        return 0;
    }
}
