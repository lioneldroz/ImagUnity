package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.Organization;
import com.imagunity.directory.admin.LocalInterface.Refusal;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Onglet des box de l'organisation : liste, renouvellement, révocation. */
final class BoxTab {

    /** Entrées actives qui expirent dans ce délai : proposées au renouvellement. */
    static final Duration RENEW_BEFORE = Duration.ofDays(15);

    private final InterfaceSession session;
    private final DirectoryCalls calls;
    private final long days;
    private final Clock clock;
    private final PrintStream out;

    BoxTab(InterfaceSession session, DirectoryCalls calls, long days, Clock clock, PrintStream out) {
        this.session = session;
        this.calls = calls;
        this.days = days;
        this.clock = clock;
        this.out = out;
    }

    List<Map<String, Object>> boxes() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Published<BoxEntry> p : session.directory().entries().values()) {
            BoxEntry e = p.content();
            BoxEntry.Status status = e.statusAt(now);
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("boxId", e.boxId().toString());
            b.put("nom", e.displayName());
            b.put("groupes", e.groups());
            b.put("statut", status.name());
            b.put("serie", e.serial());
            b.put("valideDu", e.validFrom().toString());
            b.put("valideJusquau", e.validUntil().toString());
            b.put("empreinte", HybridPublicKey.decode(e.signingKeys()).shortCode());
            if (e.revoked()) {
                b.put("revoqueeLe", e.revokedAt().toString());
                b.put("motif", e.revocationReason());
            }
            b.put("aRenouveler", status == BoxEntry.Status.EXPIRED || status == BoxEntry.Status.ACTIVE
                    && e.validUntil().isBefore(now.plus(RENEW_BEFORE)));
            list.add(b);
        }
        list.sort(Comparator.comparing(b -> ((String) b.get("nom")).toLowerCase(Locale.ROOT)));
        return list;
    }

    private static List<UUID> boxIds(JsonNode body) {
        List<UUID> ids = new ArrayList<>();
        try {
            body.path("boxIds").forEach(id -> ids.add(UUID.fromString(id.asString())));
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "Identifiant de box mal formé");
        }
        if (ids.isEmpty() || ids.size() > 500) {
            throw new Refusal(400, "Choisir de 1 à 500 box à renouveler");
        }
        return ids;
    }

    /** Renouvelle les entrées choisies (mêmes clés, adresses et groupes), relues dans l'annuaire à l'instant. */
    Map<String, Object> renew(JsonNode body) throws IOException {
        List<UUID> ids = boxIds(body);
        Map<UUID, Published<BoxEntry>> all = session.directory().entries();
        for (UUID id : ids) {
            Published<BoxEntry> p = all.get(id);
            if (p == null) {
                throw new Refusal(404, "Box " + id + " absente de l'annuaire");
            }
            if (p.content().revoked()) {
                throw new Refusal(409, "Box « " + p.content().displayName() + " » révoquée : pas de renouvellement");
            }
        }
        Organization organization = session.signer(body);
        List<String> done = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (UUID id : ids) {
            Published<BoxEntry> p = all.get(id);
            HttpResponse<String> response = calls.post("/directory/v1/entries",
                    organization.renew(p.document(), clock.instant(), Duration.ofDays(days),
                            calls.reportedProtocols(p.content())));
            if (DirectoryCalls.accepted(response)) {
                done.add(p.content().displayName());
            } else {
                failed.add(p.content().displayName() + " (HTTP " + response.statusCode() + " : " + response.body()
                        + ")");
            }
        }
        String message = done.size() + " entrée(s) renouvelée(s) pour " + days + " jours"
                + (failed.isEmpty() ? "" : " ; refusée(s) par l'annuaire : " + String.join(", ", failed));
        out.println(message);
        if (done.isEmpty()) {
            throw new Refusal(502, message);
        }
        return session.answer(message);
    }

    /** Révoque une box : entrée de numéro suivant, marquée révoquée, avec le motif. */
    Map<String, Object> revoke(JsonNode body) throws IOException {
        UUID boxId = InterfaceSession.boxId(body);
        String reason = InterfaceSession.reason(body);
        Published<BoxEntry> p = session.directory().entries().get(boxId);
        if (p == null) {
            throw new Refusal(404, "Box " + boxId + " absente de l'annuaire");
        }
        if (p.content().revoked()) {
            throw new Refusal(409, "Box « " + p.content().displayName() + " » déjà révoquée");
        }
        if (!p.content().displayName().equals(body.path("confirmation").asString(""))) {
            throw new Refusal(422, "Recopier exactement le nom de la box pour confirmer la révocation");
        }
        Organization organization = session.signer(body);
        session.publish("/directory/v1/entries", organization.revoke(p.document(), clock.instant(), reason),
                "Révocation");
        String message = "Box « " + p.content().displayName() + " » révoquée : les autres box cessent d'échanger avec "
                + "elle à leur prochaine lecture de l'annuaire";
        out.println(message + " (" + boxId + ", motif : " + reason + ")");
        return session.answer(message);
    }
}
