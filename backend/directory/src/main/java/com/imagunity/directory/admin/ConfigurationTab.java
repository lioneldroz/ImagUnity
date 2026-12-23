package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.ConfigurationTrial;
import com.imagunity.directory.Json;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.Organization;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.TestRequest;
import com.imagunity.directory.admin.LocalInterface.Refusal;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Onglet de la configuration des box : nœuds et routes DICOM, signés ici et publiés. */
final class ConfigurationTab {

    private final InterfaceSession session;
    private final DirectoryCalls calls;
    private final Clock clock;
    private final PrintStream out;
    private final Optional<ConfigurationTrial> trial = ConfigurationTrial.available();

    ConfigurationTab(InterfaceSession session, DirectoryCalls calls, Clock clock, PrintStream out) {
        this.session = session;
        this.calls = calls;
        this.clock = clock;
        this.out = out;
    }

    /** Document en vigueur pour une box : celui de numéro le plus haut qui la vise (comme la box le choisit). */
    private static Optional<CentralConfiguration> effective(List<Published<CentralConfiguration>> all, BoxEntry entry) {
        return all.stream().map(Published::content)
                .filter(c -> c.target().includes(entry.boxId(), entry.groups()))
                .max(Comparator.comparingLong(CentralConfiguration::sequence));
    }

    /** Version appliquée et dernier refus de chaque box, d'après leurs comptes rendus (compte du responsable). */
    private Map<String, JsonNode> reports() {
        Map<String, JsonNode> reports = new LinkedHashMap<>();
        try {
            HttpResponse<String> response = calls.get("/admin/api/state", true);
            if (response.statusCode() == 200) {
                for (JsonNode box : Json.MAPPER.readTree(response.body()).path("boxes")) {
                    reports.put(box.path("boxId").asString(""), box);
                }
            }
        } catch (IOException | RuntimeException e) {
            // comptes rendus facultatifs : l'onglet s'affiche sans eux
        }
        return reports;
    }

    /**
     * Pour chaque box active : document en vigueur (nœuds, routes, règles), version qu'elle applique ; et les box
     * qu'une route peut désigner (celles de l'organisation, et celles des partenaires reconnus).
     */
    Map<String, Object> configurations() throws IOException {
        Instant now = clock.instant();
        List<Published<CentralConfiguration>> all = session.configurations();
        Map<String, JsonNode> reports = reports();
        List<Map<String, Object>> boxes = new ArrayList<>();
        List<Map<String, Object>> targets = new ArrayList<>();
        for (Published<BoxEntry> p : session.directory().entries().values()) {
            BoxEntry e = p.content();
            if (e.statusAt(now) != BoxEntry.Status.ACTIVE) {
                continue;
            }
            targets.add(Map.of("boxId", e.boxId().toString(), "nom", e.displayName(), "organisation",
                    session.publicKey().organization()));
            Map<String, Object> box = new LinkedHashMap<>();
            box.put("boxId", e.boxId().toString());
            box.put("nom", e.displayName());
            box.put("groupes", e.groups());
            Optional<CentralConfiguration> c = effective(all, e);
            box.put("numero", c.map(CentralConfiguration::sequence).orElse(0L));
            box.put("cible", c.map(x -> x.target().all() ? "toute l'organisation" : x.target().boxes()
                    .contains(e.boxId()) ? "cette box" : "groupes " + String.join(", ", x.target().groups()))
                    .orElse(null));
            box.put("dicom", c.map(CentralConfiguration::dicom).orElse(null));
            box.put("historique", c.map(CentralConfiguration::history).orElse(null));
            box.put("priorite", c.map(x -> x.priority() != null).orElse(false));
            box.put("routage", c.map(x -> x.routing() != null).orElse(false));
            JsonNode r = reports.get(e.boxId().toString());
            if (r != null) {
                box.put("appliquee", r.path("applied").isNumber() ? r.get("applied").asLong() : null);
                box.put("refusee", r.path("refused").isNumber() ? r.get("refused").asLong() : null);
                box.put("refus", r.path("refusal").isString() ? r.get("refusal").asString() : null);
            }
            if (c.map(CentralConfiguration::dicom).isPresent()) {
                box.put("appareils", devices(e));
            }
            boxes.add(box);
        }
        for (Published<Recognition> pr : session.recognitions()) {
            Recognition rec = pr.content();
            if (rec.statusAt(now) != BoxEntry.Status.ACTIVE) {
                continue;
            }
            try {
                for (Published<BoxEntry> p : session.directory().entries(rec.partner()).values()) {
                    BoxEntry e = p.content();
                    if (e.statusAt(now) == BoxEntry.Status.ACTIVE) {
                        targets.add(Map.of("boxId", e.boxId().toString(), "nom", e.displayName(), "organisation",
                                rec.partner().organization()));
                    }
                }
            } catch (IOException | RuntimeException e) {
                // annuaire du partenaire illisible : ses box ne sont pas proposées
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("box", boxes);
        result.put("destinations", targets);
        result.put("prochainNumero", all.stream().mapToLong(c -> c.content().sequence()).max().orElse(0) + 1);
        return result;
    }

    /**
     * Essai de la configuration en cours d'édition sur un examen fictif : route qu'une instance suivrait, avec le code
     * de routage de la box. Rien n'est signé ni publié.
     */
    Map<String, Object> tryConfiguration(JsonNode body) {
        ConfigurationTrial trial = this.trial.orElseThrow(() -> new Refusal(501,
                "Essai indisponible dans cette installation de l'outil"));
        CentralConfiguration.Dicom dicom = dicom(body);
        String from = body.path("de").asString("").strip();
        try {
            Map<String, String> fields = fields(body.path("champs").asString(""));
            ConfigurationTrial.Result result;
            if (body.path("sens").asString("").equals("reception")) {
                result = trial.incoming(dicom, from.isEmpty() ? null : UUID.fromString(from), fields);
            } else {
                result = trial.outgoing(dicom, from, body.path("aetAppele").asString(""), fields);
            }
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("route", result.route());
            answer.put("rang", result.rank());
            answer.put("vers", result.to());
            return answer;
        } catch (IllegalArgumentException e) {
            throw new Refusal(422, e.getMessage());
        }
    }

    /**
     * « Tester maintenant » : demande signée à la box d'essayer tout de suite la connexion de chacune de ses
     * destinations, déposée dans l'annuaire, qui réveille la box ; elle répond par son compte rendu.
     */
    Map<String, Object> requestTest(JsonNode body) throws IOException {
        BoxEntry box = activeBox(body);
        Organization organization = session.signer(body);
        SignedDocument request = organization.signTestRequest(box.boxId(), clock.instant());
        HttpResponse<String> response = calls.post("/directory/v1/test-requests", request);
        if (response.statusCode() == 404) {
            throw new Refusal(502, "L'annuaire ne connaît pas les demandes d'essai : mettez-le à jour. La box essaie "
                    + "de toute façon ses destinations toutes les 30 minutes.");
        }
        if (!DirectoryCalls.accepted(response)) {
            throw new Refusal(502, "Demande d'essai refusée par l'annuaire (HTTP " + response.statusCode() + ")");
        }
        TestRequest sent = Json.read(request.payload(), TestRequest.class, "Demande d'essai");
        String message = "Essai de connexion demandé à « " + box.displayName() + " » : elle répond dans "
                + "quelques secondes (au plus à sa prochaine lecture de l'annuaire)";
        out.println(message);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("id", sent.id());
        answer.put("le", sent.requestedAt().toString());
        answer.put("message", message);
        answer.put("phrase", session.phraseState());
        return answer;
    }

    /** Champs d'un examen fictif : {@code Modality=CT; SeriesDescription=THORAX}. */
    static Map<String, String> fields(String text) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : text.split(";")) {
            if (part.isBlank()) {
                continue;
            }
            int equals = part.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("Champ « " + part.strip() + " » : écrire Mot-clé=valeur, par "
                        + "exemple Modality=CT");
            }
            fields.put(part.substring(0, equals).strip(), part.substring(equals + 1).strip());
        }
        return fields;
    }

    /**
     * Ce que la box constate de ses appareils (essais de connexion, envois reçus), d'après son dernier compte rendu
     * signé par elle ; vide sans compte rendu lisible.
     */
    private Map<String, Object> devices(BoxEntry entry) {
        Map<String, Object> devices = new LinkedHashMap<>();
        try {
            calls.report(entry).ifPresent(report -> {
                Map<String, NodeCheck> nodes = new LinkedHashMap<>();
                report.nodes().forEach(check -> nodes.put(check.node(), check));
                devices.put("le", report.reportedAt().toString());
                devices.put("noeuds", nodes);
                devices.put("essai", report.answered());
            });
        } catch (IOException | RuntimeException ex) {
            // compte rendu facultatif : les appareils s'affichent sans leur état
        }
        return devices;
    }

    /**
     * Signe et publie la configuration DICOM d'une box : un document qui la vise elle seule, de numéro suivant, qui
     * garde les règles de priorité du document en vigueur pour elle, et la conservation de l'historique si l'appel n'en
     * fixe pas une autre (l'ancien bloc de routage n'est pas repris : les box ne l'appliquent plus).
     */
    Map<String, Object> publishConfiguration(JsonNode body) throws IOException {
        BoxEntry box = activeBox(body);
        CentralConfiguration.Dicom dicom = dicom(body);
        List<Published<CentralConfiguration>> all = session.configurations();
        Optional<CentralConfiguration> current = effective(all, box);
        long sequence = all.stream().mapToLong(c -> c.content().sequence()).max().orElse(0) + 1;
        String comment = body.path("motif").asString("").strip();
        CentralConfiguration draft = CentralConfiguration.draft(session.publicKey().organization(),
                CentralConfiguration.Target.of(List.of(box.boxId())), sequence, clock.instant(), "responsable",
                comment.isEmpty() ? null : comment, current.map(CentralConfiguration::priority).orElse(null),
                null, dicom, history(body).or(() -> current.map(CentralConfiguration::history)).orElse(null));
        Organization organization = session.signer(body);
        HttpResponse<String> response = calls.post("/directory/v1/configurations", organization
                .signConfiguration(draft));
        if (!DirectoryCalls.accepted(response)) {
            String detail = response.body();
            try {
                detail = Json.MAPPER.readTree(response.body()).path("detail").asString(detail);
            } catch (RuntimeException ignored) {
                // corps non JSON : tel quel
            }
            throw new Refusal(response.statusCode() == 422 ? 422 : 502, "Publication refusée par l'annuaire : "
                    + detail);
        }
        String message = "Configuration n° " + sequence + " de « " + box.displayName() + " » signée et "
                + "publiée : la box l'applique à sa prochaine lecture de l'annuaire";
        out.println(message);
        return session.answer(message);
    }

    /** Box visée par l'appel : publiée par l'organisation, et active. */
    private BoxEntry activeBox(JsonNode body) throws IOException {
        UUID boxId = InterfaceSession.boxId(body);
        Published<BoxEntry> p = session.directory().entries().get(boxId);
        if (p == null || p.content().statusAt(clock.instant()) != BoxEntry.Status.ACTIVE) {
            throw new Refusal(404, "Box " + boxId + " absente de l'annuaire ou inactive");
        }
        return p.content();
    }

    /** Conservation de l'historique demandée ; vide si l'appel n'en dit rien. */
    private static Optional<CentralConfiguration.History> history(JsonNode body) {
        try {
            return Optional.ofNullable(Json.MAPPER.treeToValue(body.path("history"),
                    CentralConfiguration.History.class));
        } catch (RuntimeException e) {
            throw new Refusal(422, "Conservation de l'historique illisible : " + e.getMessage());
        }
    }

    private static CentralConfiguration.Dicom dicom(JsonNode body) {
        CentralConfiguration.Dicom dicom;
        try {
            dicom = Json.MAPPER.treeToValue(body.path("dicom"), CentralConfiguration.Dicom.class);
        } catch (RuntimeException e) {
            throw new Refusal(422, "Configuration DICOM illisible : " + e.getMessage());
        }
        if (dicom == null) {
            throw new Refusal(422, "Configuration DICOM absente");
        }
        return dicom;
    }
}
