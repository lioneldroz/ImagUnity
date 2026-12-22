package com.imagunity.directory.admin;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Organization;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.LocalInterface.Refusal;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** Onglet des organisations partenaires : reconnaissance, renouvellement, révocation. */
final class PartnerTab {

    private final InterfaceSession session;
    private final long days;
    private final Clock clock;
    private final PrintStream out;

    PartnerTab(InterfaceSession session, long days, Clock clock, PrintStream out) {
        this.session = session;
        this.days = days;
        this.clock = clock;
        this.out = out;
    }

    private Published<Recognition> recognition(JsonNode body) throws IOException {
        String fingerprint = body.path("empreinte").asString("");
        return session.recognitions().stream().filter(r -> r.content().partner().fingerprint().equals(fingerprint))
                .findFirst().orElseThrow(() -> new Refusal(404, "Organisation partenaire inconnue"));
    }

    List<Map<String, Object>> partners() throws IOException {
        Instant now = clock.instant();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Published<Recognition> p : session.recognitions()) {
            Recognition r = p.content();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("organisation", r.partner().organization());
            m.put("empreinte", r.partner().fingerprint());
            m.put("empreinteCourte", r.partner().shortCode());
            m.put("statut", r.statusAt(now).name());
            m.put("serie", r.serial());
            m.put("valideJusquau", r.validUntil().toString());
            m.put("annuaire", r.partner().directory());
            m.put("relais", r.partner().relays());
            m.put("groupesLocaux", r.scope().localGroups());
            m.put("groupesPartenaire", r.scope().partnerGroups());
            if (r.revoked()) {
                m.put("revoqueeLe", r.revokedAt().toString());
                m.put("motif", r.revocationReason());
            }
            list.add(m);
        }
        list.sort(Comparator.comparing(m -> (String) m.get("organisation")));
        return list;
    }

    private static KeyFiles.OrganizationPublicKey pastedKey(JsonNode body) {
        String text = body.path("cle").asString("");
        if (text.isBlank()) {
            throw new Refusal(422, "Coller le contenu du fichier de clé publique du partenaire (.pub.json)");
        }
        try {
            return KeyFiles.parseOrganizationPublic(text);
        } catch (DirectoryException | IllegalArgumentException e) {
            throw new Refusal(422, "Clé publique du partenaire illisible : " + e.getMessage());
        }
    }

    /** Organisation et empreinte de la clé collée, à comparer hors bande avant de signer. */
    Map<String, Object> partnerKey(JsonNode body) {
        KeyFiles.OrganizationPublicKey key = pastedKey(body);
        if (key.key().fingerprint().equals(session.publicKey().key().fingerprint())) {
            throw new Refusal(422, "C'est la clé de cette organisation");
        }
        return Map.of("organisation", key.organization(), "empreinteCourte", key.key().shortCode(),
                "empreinte", key.key().fingerprint());
    }

    /** Reconnaît une organisation (ou réémet sa reconnaissance), après confirmation de son empreinte. */
    Map<String, Object> recognize(JsonNode body) throws IOException {
        KeyFiles.OrganizationPublicKey key = pastedKey(body);
        if (!key.key().fingerprint().equals(body.path("empreinte").asString(""))) {
            throw new Refusal(409, "La clé collée a changé depuis l'affichage de son empreinte");
        }
        if (!body.path("empreinteVerifiee").asBoolean(false)) {
            throw new Refusal(422, "Comparer d'abord l'empreinte avec le responsable partenaire, hors bande");
        }
        Recognition.Partner partner;
        Recognition.Scope scope;
        try {
            partner = new Recognition.Partner(key.organization(), key.signingKeys(), body.path("annuaire")
                    .asString(""), InterfaceSession.list(body.path("relais")));
            scope = new Recognition.Scope(InterfaceSession.list(body.path("groupesLocaux")),
                    InterfaceSession.list(body.path("groupesPartenaire")));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new Refusal(422, e.getMessage());
        }
        Optional<Published<Recognition>> current = session.recognitions().stream()
                .filter(r -> r.content().partner().fingerprint().equals(partner.fingerprint())).findFirst();
        Organization organization = session.signer(body);
        SignedDocument document = organization.recognize(current.map(Published::document), partner, scope,
                clock.instant(), Duration.ofDays(days));
        session.publish("/directory/v1/recognitions", document, "Publication");
        String message = "Organisation « " + partner.organization() + " » reconnue (" + days + " jours)"
                + (scope.empty() ? " ; périmètre vide : aucun échange tant que des groupes ne sont pas désignés" : "")
                + ". L'échange ne marchera qu'une fois cette organisation reconnue à son tour par le partenaire";
        out.println(message);
        return session.answer(message);
    }

    Map<String, Object> renewRecognition(JsonNode body) throws IOException {
        Published<Recognition> p = recognition(body);
        Recognition r = p.content();
        Organization organization = session.signer(body);
        SignedDocument renewed = organization.renewRecognition(p.document(), r.partner(), r.scope(), clock.instant(),
                Duration.ofDays(days));
        session.publish("/directory/v1/recognitions", renewed, "Publication");
        String message = "Reconnaissance de « " + r.partner().organization() + " » renouvelée pour " + days + " jours";
        out.println(message);
        return session.answer(message);
    }

    Map<String, Object> revokeRecognition(JsonNode body) throws IOException {
        Published<Recognition> p = recognition(body);
        Recognition r = p.content();
        String reason = InterfaceSession.reason(body);
        if (r.revoked()) {
            throw new Refusal(409, "Reconnaissance déjà révoquée");
        }
        if (!r.partner().organization().equals(body.path("confirmation").asString(""))) {
            throw new Refusal(422, "Recopier exactement le nom de l'organisation pour confirmer la révocation");
        }
        Organization organization = session.signer(body);
        session.publish("/directory/v1/recognitions",
                organization.revokeRecognition(p.document(), clock.instant(), reason), "Publication");
        String message = "Reconnaissance de « " + r.partner().organization() + " » révoquée : les échanges avec ses "
                + "box cessent à la prochaine lecture de l'annuaire";
        out.println(message);
        return session.answer(message);
    }
}
