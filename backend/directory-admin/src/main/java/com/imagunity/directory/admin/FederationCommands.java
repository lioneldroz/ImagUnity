package com.imagunity.directory.admin;

import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Organization;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Commandes des organisations partenaires. */
final class FederationCommands extends AdminCommand {

    FederationCommands(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    /**
     * Reconnaît une organisation partenaire, ou réémet sa reconnaissance (périmètre, relais, validité) : signe après
     * confirmation de l'empreinte du partenaire, vérifiée hors bande, puis publie.
     */
    int recognize() throws IOException {
        KeyFiles.OrganizationPublicKey key = KeyFiles.readOrganizationPublic(Path.of(require("partenaire")));
        Recognition.Partner partner = new Recognition.Partner(key.organization(), key.signingKeys(),
                require("annuaire-partenaire"), Arrays.stream(require("relais").split(","))
                .map(String::strip).filter(r -> !r.isEmpty()).toList());
        Recognition.Scope scope = new Recognition.Scope(listOption("groupes-locaux"),
                listOption("groupes-partenaire"));
        long days = validityDays("90");
        if (days < 1 || days > 365) {
            throw new IllegalArgumentException("Validité de la reconnaissance : de 1 à 365 jours");
        }
        Optional<Published<Recognition>> current = recognitions().stream()
                .filter(p -> p.content().partner().fingerprint().equals(partner.fingerprint())).findFirst();
        out.println("Organisation partenaire « " + partner.organization() + " », empreinte " + partner.shortCode());
        out.println("  relais autorisés : " + String.join(", ", partner.relays()));
        out.println("  groupes locaux : " + describe(scope.localGroups()) + " ; groupes du partenaire : "
                + describe(scope.partnerGroups()) + (scope.empty() ? " (aucun échange possible)" : ""));
        out.println("  " + (current.isEmpty() ? "nouvelle reconnaissance" : "réémission (n° "
                + (current.get().content().serial() + 1) + ")") + ", valable " + days + " jours");
        if (!confirmed("Empreinte vérifiée avec le responsable partenaire, hors bande ? Tapez « oui »")) {
            err.println("Reconnaissance abandonnée");
            return 1;
        }
        Organization organization = organization();
        SignedDocument document = organization.recognize(current.map(Published::document), partner, scope,
                clock.instant(), Duration.ofDays(days));
        HttpResponse<String> published = post("/directory/v1/recognitions", document);
        if (!DirectoryCalls.accepted(published)) {
            return refused("Publication", published);
        }
        out.println("Reconnaissance signée et publiée. L'échange ne marchera que lorsque « " + partner.organization()
                + " » aura reconnu cette organisation à son tour.");
        return 0;
    }

    int listRecognitions() throws IOException {
        List<Published<Recognition>> list = recognitions();
        if (list.isEmpty()) {
            out.println("Aucune organisation partenaire reconnue");
        }
        for (Published<Recognition> p : list) {
            Recognition r = p.content();
            out.println("« " + r.partner().organization() + " », empreinte " + r.partner().shortCode() + " : "
                    + switch (r.statusAt(clock.instant())) {
                        case ACTIVE -> "active jusqu'au " + day(r.validUntil());
                        case EXPIRED -> "expirée le " + day(r.validUntil());
                        case REVOKED -> "révoquée le " + day(r.revokedAt()) + " (" + r.revocationReason() + ")";
                        case NOT_YET_VALID -> "valable à partir du " + day(r.validFrom());
                    } + ", n° " + r.serial());
            out.println("  groupes locaux : " + describe(r.scope().localGroups()) + " ; groupes du partenaire : "
                    + describe(r.scope().partnerGroups()) + " ; relais : " + String.join(", ", r.partner().relays()));
        }
        return 0;
    }

    int revokeRecognition() throws IOException {
        String wanted = require("empreinte").strip();
        String reason = require("motif");
        Published<Recognition> p = recognitions().stream()
                .filter(r -> r.content().partner().fingerprint().equals(wanted)
                        || r.content().partner().shortCode().equalsIgnoreCase(wanted)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Aucune reconnaissance de l'organisation d'empreinte "
                        + wanted));
        if (!confirmed("Révoquer la reconnaissance de « " + p.content().partner().organization()
                + " » ? Les échanges avec ses box cesseront. Tapez « oui »")) {
            err.println("Révocation abandonnée");
            return 1;
        }
        HttpResponse<String> published = post("/directory/v1/recognitions", organization().revokeRecognition(
                p.document(), clock.instant(), reason));
        if (!DirectoryCalls.accepted(published)) {
            return refused("Publication", published);
        }
        out.println("Reconnaissance de « " + p.content().partner().organization() + " » révoquée");
        return 0;
    }

    private static String describe(List<String> groups) {
        return groups.isEmpty() ? "aucun" : groups.contains(Recognition.ALL) ? "tous" : String.join(", ", groups);
    }
}
