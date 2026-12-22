package com.imagunity.directory.admin;

import com.imagunity.directory.FreshnessDelegation;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.Json;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.Organization;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

/** Clé de fraîcheur et sa délégation, dans les deux fichiers à installer sur le service d'annuaire. */
record FreshnessKeyFiles(Path key, Path delegation) {

    /** Délégation en place, sans vérification de sa signature. */
    FreshnessDelegation current() throws IOException {
        return Json.read(SignedDocument.fromJson(Files.readString(delegation, StandardCharsets.UTF_8)).payload(),
                FreshnessDelegation.class, "Délégation de fraîcheur");
    }

    /** Numéro de la prochaine délégation : 1, ou le suivant de celle en place. */
    long nextSerial() throws IOException {
        return Files.exists(delegation) ? current().serial() + 1 : 1;
    }

    /** Tire une nouvelle clé, la délègue sous ce numéro et remplace les deux fichiers. */
    void renew(Organization organization, long serial, Instant now, Duration validity) throws IOException {
        HybridKeyPair pair = HybridKeyPair.generate();
        SignedDocument signed = organization.delegateFreshness(pair.publicKey(), now, validity, serial);
        Files.deleteIfExists(key);
        KeyFiles.writePrivate(key, pair, null);
        KeyFiles.replace(delegation, signed.toJson());
    }
}
