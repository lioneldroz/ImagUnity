package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.EnrollmentCode;
import com.imagunity.directory.Json;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.LocalInterface.Refusal;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Onglets de l'enrôlement : demandes en attente dans l'annuaire, et codes remis aux installateurs. */
final class EnrollmentTab {

    private final InterfaceSession session;
    private final Path codesFile;
    private final DirectoryCalls calls;
    private final long days;
    private final Clock clock;
    private final PrintStream out;

    EnrollmentTab(InterfaceSession session, Path codesFile, DirectoryCalls calls, long days, Clock clock,
                  PrintStream out) {
        this.session = session;
        this.codesFile = codesFile;
        this.calls = calls;
        this.days = days;
        this.clock = clock;
        this.out = out;
    }

    /** Entrées publiées des box, vérifiées avec la clé de l'organisation (réutilisation d'un code). */
    private Optional<BoxEntry> publishedEntry(UUID boxId) throws IOException {
        return calls.publishedEntry(boxId, session.publicKey().organization(), session.publicKey().key());
    }

    List<Map<String, Object>> pending() throws IOException {
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        PendingRequest.PublishedEntries published = this::publishedEntry;
        List<Map<String, Object>> list = new ArrayList<>();
        for (JsonNode item : listed()) {
            Optional<PendingRequest> assessed = PendingRequest.assess(item, codes, clock.instant(), published);
            if (assessed.isEmpty()) {
                continue;
            }
            PendingRequest p = assessed.get();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("boxId", p.boxId().toString());
            d.put("statut", p.status().label);
            d.put("detail", p.detail());
            d.put("recueLe", item.path("receivedAt").isMissingNode() ? null : item.get("receivedAt").asString());
            if (p.request() != null) {
                d.put("nomPropose", p.request().displayName());
                d.put("empreinte", p.fingerprint());
            }
            if (p.code() != null && p.status() == PendingRequest.Status.CODE_VERIFIE) {
                d.put("nom", p.code().name());
                d.put("groupes", p.code().groups());
            }
            list.add(d);
        }
        return list;
    }

    private JsonNode listed() throws IOException {
        HttpResponse<String> response = calls.get("/directory/v1/enrollment-requests", true);
        if (response.statusCode() != 200) {
            throw new Refusal(502, "Lecture des demandes refusée par l'annuaire (HTTP " + response.statusCode()
                    + ")" + (response.statusCode() == 401 ? " : compte du responsable incorrect" : ""));
        }
        return Json.MAPPER.readTree(response.body());
    }

    /** Demande en attente de cette box, réexaminée à l'instant : rien n'est repris de la page. */
    private PendingRequest current(JsonNode body) throws IOException {
        UUID boxId = InterfaceSession.boxId(body);
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        PendingRequest.PublishedEntries published = this::publishedEntry;
        for (JsonNode item : listed()) {
            Optional<PendingRequest> p = PendingRequest.assess(item, codes, clock.instant(), published);
            if (p.isPresent() && p.get().boxId().equals(boxId)) {
                return p.get();
            }
        }
        throw new Refusal(404, "Plus de demande en attente pour la box " + boxId + " : déjà traitée ?");
    }

    Map<String, Object> validate(JsonNode body) throws IOException {
        PendingRequest p = current(body);
        if (!p.signable()) {
            throw new Refusal(409, "Validation impossible : " + p.detail());
        }
        if (!p.fingerprint().equals(body.path("empreinte").asString())) {
            throw new Refusal(409, "La demande de cette box a changé depuis l'affichage : actualiser et comparer "
                    + "à nouveau l'empreinte");
        }
        String name;
        List<String> groups;
        if (p.status() == PendingRequest.Status.CODE_VERIFIE) {
            name = p.code().name();
            groups = p.code().groups();
        } else {
            if (!body.path("empreinteVerifiee").asBoolean(false)) {
                throw new Refusal(422, "Demande sans code : comparer d'abord l'empreinte avec l'installateur");
            }
            String chosen = body.path("nom").asString("").strip();
            name = chosen.isEmpty() ? p.request().displayName() : chosen;
            if (name.length() > 256) {
                throw new Refusal(422, "Nom de box trop long (256 caractères au plus)");
            }
            groups = BoxEntry.groups(InterfaceSession.list(body.path("groupes")));
        }
        Organization organization = session.signer(body);
        long serial = calls.nextSerial(p.boxId(), organization.id(), organization.publicKey());
        SignedDocument entry = organization.enroll(p.submission().request(), clock.instant(), Duration.ofDays(days),
                serial, groups, name);
        session.publish("/directory/v1/entries", entry, "Publication");
        if (p.code() != null) {
            EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
            codes.replace(p.code(), p.code().used(p.boxId(), p.keyFingerprint(), clock.instant())).write(codesFile);
        }
        String message = "Box « " + name + " » enrôlée et publiée (n° " + serial + ", " + days + " jours"
                + (groups.isEmpty() ? "" : ", groupes " + String.join(", ", groups)) + ")";
        out.println(message + " : " + p.boxId());
        return session.answer(message);
    }

    Map<String, Object> refuse(JsonNode body) throws IOException {
        UUID boxId = InterfaceSession.boxId(body);
        HttpResponse<String> response = calls.delete("/directory/v1/enrollment-requests/" + boxId);
        if (response.statusCode() == 404) {
            throw new Refusal(404, "Plus de demande en attente pour la box " + boxId + " : déjà traitée ?");
        }
        if (response.statusCode() != 204 && response.statusCode() != 200) {
            throw new Refusal(502, "Refus non enregistré par l'annuaire (HTTP " + response.statusCode() + ")");
        }
        out.println("Demande de la box " + boxId + " refusée");
        return Map.of("message", "Demande refusée : les nouveaux envois de cette box seront ignorés 30 jours");
    }

    List<Map<String, Object>> codes() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (EnrollmentCodes.Entry c : EnrollmentCodes.read(codesFile).codes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", EnrollmentCode.id(c.code()));
            m.put("nom", c.name());
            m.put("groupes", c.groups());
            m.put("creeLe", c.createdAt().toString());
            m.put("expireLe", c.expiresAt().toString());
            if (c.usedAt() != null) {
                m.put("statut", "utilise");
                m.put("utiliseLe", c.usedAt().toString());
                m.put("boxId", c.boxId().toString());
            } else if (!now.isBefore(c.expiresAt())) {
                m.put("statut", "expire");
            } else {
                m.put("statut", "libre");
                m.put("code", c.code());
            }
            list.add(m);
        }
        Collections.reverse(list);
        return list;
    }

    Map<String, Object> createCode(JsonNode body) throws IOException {
        EnrollmentCodes.Entry entry = EnrollmentCodes.create(body.path("nom").asString(""),
                InterfaceSession.list(body.path("groupes")), body.path("validiteJours").asLong(30),
                clock.instant());
        EnrollmentCodes.read(codesFile).with(entry).write(codesFile);
        out.println("Code d'enrôlement tiré pour la box « " + entry.name() + " », valable jusqu'au "
                + entry.expiresAt().atZone(ZoneOffset.UTC).toLocalDate());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", "Code tiré pour la box « " + entry.name() + " » : à transmettre hors bande à l'installateur");
        m.put("code", entry.code());
        m.put("nom", entry.name());
        m.put("groupes", entry.groups());
        m.put("expireLe", entry.expiresAt().toString());
        m.put("ligne", "IMAGUNITY_DIRECTORY_ENROLLMENT_CODE=" + entry.code());
        return m;
    }

    /** Retire un code pas encore utilisé : une box qui le présenterait n'est plus reconnue. */
    Map<String, Object> removeCode(JsonNode body) throws IOException {
        String id = body.path("id").asString("");
        EnrollmentCodes codes = EnrollmentCodes.read(codesFile);
        EnrollmentCodes.Entry entry = codes.byId(id).orElseThrow(() -> new Refusal(404, "Code inconnu"));
        if (entry.usedAt() != null) {
            throw new Refusal(409, "Code déjà utilisé par la box " + entry.boxId() + " : gardé pour mémoire");
        }
        codes.without(entry).write(codesFile);
        out.println("Code d'enrôlement de la box « " + entry.name() + " » retiré");
        return Map.of("message", "Code de la box « " + entry.name() + " » retiré");
    }
}
