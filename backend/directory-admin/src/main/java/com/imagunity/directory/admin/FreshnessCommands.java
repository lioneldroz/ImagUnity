package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.Freshness;
import com.imagunity.directory.FreshnessDelegation;
import com.imagunity.directory.FreshnessProof;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.admin.PublishedDirectory.Published;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/** Commandes de la preuve de fraîcheur de l'annuaire. */
final class FreshnessCommands extends AdminCommand {

    FreshnessCommands(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    /**
     * Délègue la signature des preuves de fraîcheur à une nouvelle clé, à installer sur le service d'annuaire avec sa
     * délégation. Numéro suivant si une délégation existe déjà dans le fichier de sortie.
     */
    int delegateFreshness() throws IOException {
        FreshnessKeyFiles files = new FreshnessKeyFiles(Path.of(require("sortie-cle")),
                Path.of(require("sortie-delegation")));
        long days = validityDays("30");
        if (days < 1 || days > 90) {
            throw new IllegalArgumentException("Validité de la délégation : de 1 à 90 jours");
        }
        long serial = files.nextSerial();
        files.renew(organization(), serial, clock.instant(), Duration.ofDays(days));
        out.println("Clé de fraîcheur n° " + serial + " déléguée jusqu'au " + day(clock.instant().plus(Duration.ofDays(
                days))) + " : " + files.key() + " et " + files.delegation());
        out.println("À installer sur le service d'annuaire (IMAGUNITY_DIRECTORY_FRESHNESS_KEY et "
                + "IMAGUNITY_DIRECTORY_FRESHNESS_DELEGATION), puis à renouveler avant la fin de la délégation.");
        return 0;
    }

    /**
     * Vérifie la preuve de fraîcheur publiée par l'annuaire : signatures, âge, et accord avec les entrées et
     * reconnaissances publiées (un annuaire qui retiendrait une révocation se verrait ici).
     */
    int checkFreshness() throws IOException {
        KeyFiles.OrganizationPublicKey own = KeyFiles.readOrganizationPublic(Path.of(require("cles") + ".pub.json"));
        String known = givenAccount();
        DirectoryClient client = new DirectoryClient(URI.create(require("annuaire")), Duration.ofSeconds(20))
                .account(known != null && known.contains(":") ? known : null);
        Optional<Freshness> served = client.fetchFreshness();
        if (served.isEmpty()) {
            err.println("L'annuaire ne publie pas de preuve de fraîcheur (clé de fraîcheur non installée)");
            return 1;
        }
        FreshnessProof proof = served.get().verify(own.organization(), own.key(), clock.instant());
        FreshnessDelegation delegation = served.get().delegationContent();
        Duration age = Duration.between(proof.issuedAt(), clock.instant());
        out.println("Preuve de fraîcheur valide, signée il y a " + Math.max(0, age.toMinutes()) + " min par la clé "
                + "déléguée n° " + delegation.serial() + " (jusqu'au " + day(delegation.validUntil()) + ") : "
                + proof.entries().size() + " box, " + proof.recognitions().size() + " reconnaissance(s)");
        int problems = 0;
        if (Duration.between(clock.instant(), delegation.validUntil()).compareTo(Duration.ofDays(7)) < 0) {
            out.println("Attention : délégation proche de sa fin, à renouveler (fraicheur-deleguer)");
            problems++;
        }
        EntryVerifier verifier = new EntryVerifier(own.organization(), own.key(), SerialMemory.inMemory(), clock);
        for (SignedDocument document : client.fetch()) {
            BoxEntry e;
            try {
                e = verifier.verify(document).entry();
            } catch (DirectoryException ex) {
                continue;
            }
            Long announced = proof.entries().get(e.boxId());
            if (announced == null || announced != e.serial()) {
                out.println("Écart : box « " + e.displayName() + " » publiée au n° " + e.serial() + ", preuve au n° "
                        + announced);
                problems++;
            }
        }
        for (Published<Recognition> p : recognitions()) {
            Long announced = proof.recognitions().get(p.content().partner().fingerprint());
            if (announced == null || announced != p.content().serial()) {
                out.println("Écart : reconnaissance de « " + p.content().partner().organization() + " » publiée au n° "
                        + p.content().serial() + ", preuve au n° " + announced);
                problems++;
            }
        }
        if (problems == 0) {
            out.println("La preuve correspond aux entrées et reconnaissances publiées");
        }
        return problems == 0 ? 0 : 1;
    }
}
