package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EnrollmentRequest;
import com.imagunity.directory.EnrollmentSubmission;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.Json;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** Commandes des entrées de box : enrôlement (avec ou sans code), publication, renouvellement, révocation. */
final class EntryCommands extends AdminCommand {

    EntryCommands(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    int enroll() throws IOException {
        Organization organization = organization();
        SignedDocument request = read(Path.of(require("demande")));
        EnrollmentRequest r = EnrollmentRequest.verify(request);
        long days = validityDays("90");
        long serial = Long.parseLong(options.getOrDefault("serie", "1"));
        List<String> groups = listOption("groupes");
        SignedDocument entry = organization.enroll(request, clock.instant(), Duration.ofDays(days), serial, groups);
        write(Path.of(require("sortie")), entry);
        out.println("Box « " + r.displayName() + " » (" + r.boxId() + ") enrôlée pour " + days + " jours, n° "
                + serial + (groups.isEmpty() ? "" : ", groupes " + BoxEntry.groups(groups)));
        out.println("Vérifiez hors bande l'empreinte de la box avec son installateur : "
                + HybridPublicKey.decode(r.signingKeys()).shortCode());
        if (r.encryptionKeys() == null) {
            out.println("Attention : demande sans clés de chiffrement ; les box qui exigent le chiffrement refuseront "
                    + "d'envoyer à cette box. Refaire la demande avec une box à jour.");
        }
        return 0;
    }

    int revoke() throws IOException {
        Organization organization = organization();
        SignedDocument revoked = organization.revoke(read(Path.of(require("entree"))), clock.instant(),
                require("motif"));
        write(Path.of(require("sortie")), revoked);
        out.println("Révocation signée : à publier dans l'annuaire");
        return 0;
    }

    int verify() throws IOException {
        KeyFiles.OrganizationPublicKey key = KeyFiles.readOrganizationPublic(Path.of(require("cle-publique")));
        EntryVerifier verifier = new EntryVerifier(key.organization(), key.key(), SerialMemory.inMemory(), clock);
        EntryVerifier.Verified verified = verifier.verify(read(Path.of(require("entree"))));
        BoxEntry e = verified.entry();
        out.println("Signature valide. Box « " + e.displayName() + " » (" + e.boxId() + "), n° " + e.serial() + " : "
                + verified.status());
        out.println(e.encryptionKeys() == null ? "Pas de clés de chiffrement : entrée à réémettre"
                : "Clés de chiffrement publiées (X25519 + ML-KEM-768)");
        return verified.usable() ? 0 : 1;
    }

    int publish() throws IOException {
        SignedDocument entry = read(Path.of(require("entree")));
        HttpResponse<String> response = post("/directory/v1/entries", entry);
        return report(response, "Entrée publiée dans l'annuaire",
                "Entrée déjà publiée à l'identique");
    }

    /** Tire un code d'enrôlement pour une box à venir, et le garde dans le fichier des codes du responsable. */
    int createCode() throws IOException {
        Path file = Path.of(require("codes"));
        String name = require("nom");
        List<String> groups = BoxEntry.groups(listOption("groupes"));
        EnrollmentCodes.Entry entry = EnrollmentCodes.create(name, groups,
                validityDays("30"), clock.instant());
        EnrollmentCodes.read(file).with(entry).write(file);
        out.println("Code d'enrôlement de la box « " + entry.name() + " »" + (groups.isEmpty() ? "" : ", groupes "
                + groups) + ", valable jusqu'au " + day(entry.expiresAt()) + " : " + entry.code());
        out.println("À donner à l'installateur de la box, qui le recopie dans sa configuration :");
        out.println("  IMAGUNITY_DIRECTORY_ENROLLMENT_CODE=" + entry.code());
        return 0;
    }

    /**
     * Enrôle les box dont la demande attend dans l'annuaire et porte la preuve d'un code d'enrôlement de ce
     * responsable : signe leur entrée (nom et groupes du code), la publie, et marque le code comme utilisé.
     */
    int enrollPending() throws IOException {
        Organization organization = organization();
        Path file = Path.of(require("codes"));
        EnrollmentCodes codes = EnrollmentCodes.read(file);
        long days = validityDays("90");
        HttpResponse<String> response = get("/directory/v1/enrollment-requests", true);
        if (response.statusCode() != 200) {
            return refused("Lecture des demandes", response);
        }
        JsonNode pending = Json.MAPPER.readTree(response.body());
        DirectoryCalls calls = calls();
        PendingRequest.PublishedEntries entries = id -> calls.publishedEntry(id, organization.id(),
                organization.publicKey());
        int enrolled = 0;
        int skipped = 0;
        for (JsonNode item : pending) {
            Optional<PendingRequest> assessed = PendingRequest.assess(item, codes, clock.instant(), entries);
            if (assessed.isEmpty() || assessed.get().status() == PendingRequest.Status.ILLISIBLE) {
                err.println("Demande illisible ou mal signée : laissée de côté"
                        + assessed.map(a -> " (" + a.detail() + ")").orElse(""));
                skipped++;
                continue;
            }
            PendingRequest p = assessed.get();
            if (p.status() != PendingRequest.Status.CODE_VERIFIE) {
                out.println(p.label() + " : " + p.detail() + (p.status() == PendingRequest.Status.SANS_CODE
                        ? " (enroler, ou l'interface du responsable)" : ""));
                skipped++;
                continue;
            }
            EnrollmentRequest request = p.request();
            EnrollmentSubmission submission = p.submission();
            EnrollmentCodes.Entry c = p.code();
            long serial;
            try {
                serial = calls.nextSerial(request.boxId(), organization.id(), organization.publicKey());
            } catch (DirectoryException e) {
                err.println("Demande de la box " + request.boxId() + " laissée de côté : " + e.getMessage());
                skipped++;
                continue;
            }
            out.println("Box « " + c.name() + " »" + (c.name().equals(request.displayName()) ? ""
                    : " (nom proposé par la box : « " + request.displayName() + " »)") + ", " + request.boxId());
            out.println("  empreinte " + p.fingerprint() + ", code d'enrôlement "
                    + "vérifié, groupes " + (c.groups().isEmpty() ? "aucun" : c.groups()) + ", n° " + serial + ", "
                    + days + " jours");
            if (!confirmed("Enrôler cette box ? Tapez « oui » pour confirmer")) {
                out.println("  Laissée en attente");
                skipped++;
                continue;
            }
            SignedDocument entry = organization.enroll(submission.request(), clock.instant(), Duration.ofDays(days),
                    serial, c.groups(), c.name());
            HttpResponse<String> published = post("/directory/v1/entries", entry);
            if (!DirectoryCalls.accepted(published)) {
                err.println("  Publication refusée (HTTP " + published.statusCode() + ") : " + published.body());
                skipped++;
                continue;
            }
            // Relu : un code a pu être créé pendant la confirmation.
            codes = EnrollmentCodes.read(file).replace(c, c.used(request.boxId(), p.keyFingerprint(),
                    clock.instant()));
            codes.write(file);
            out.println("  Enrôlée et publiée");
            enrolled++;
        }
        out.println(enrolled + " box enrôlée(s), " + skipped + " demande(s) laissée(s) de côté");
        return 0;
    }

    /** Renouvelle d'un coup les entrées actives qui expirent bientôt (mêmes clés, adresses et groupes). */
    int renewAll() throws IOException {
        Organization organization = organization();
        long before = Long.parseLong(options.getOrDefault("avant-jours", "15"));
        long days = validityDays("90");
        Instant limit = clock.instant().plus(Duration.ofDays(before));
        List<Published<BoxEntry>> due = new ArrayList<>();
        for (Published<BoxEntry> p : published().entries().values()) {
            BoxEntry e = p.content();
            if (e.statusAt(clock.instant()) == BoxEntry.Status.ACTIVE && e.validUntil().isBefore(limit)) {
                out.println("« " + e.displayName() + " » (" + e.boxId() + ") : expire le " + day(e.validUntil()));
                due.add(p);
            }
        }
        if (due.isEmpty()) {
            out.println("Aucune entrée n'expire dans les " + before + " jours");
            return 0;
        }
        if (!confirmed("Renouveler ces " + due.size() + " entrée(s) pour " + days + " jours ? Tapez « oui »")) {
            err.println("Renouvellement abandonné");
            return 1;
        }
        int failures = 0;
        for (Published<BoxEntry> p : due) {
            // Versions du protocole : celles du dernier compte rendu de la box (une box mise à jour les annonce ainsi).
            List<String> protocols = calls().reportedProtocols(p.content());
            HttpResponse<String> published = post("/directory/v1/entries",
                    organization.renew(p.document(), clock.instant(), Duration.ofDays(days), protocols));
            if (!DirectoryCalls.accepted(published)) {
                err.println("Publication refusée (HTTP " + published.statusCode() + ") : " + published.body());
                failures++;
            }
        }
        out.println((due.size() - failures) + " entrée(s) renouvelée(s)" + (failures == 0 ? "" : ", " + failures
                + " refusée(s)"));
        return failures == 0 ? 0 : 1;
    }
}
