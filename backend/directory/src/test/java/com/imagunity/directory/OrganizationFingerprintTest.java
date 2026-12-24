package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.HybridPublicKey;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Empreinte de la clé du responsable, affichée à l'installation d'une box. */
class OrganizationFingerprintTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @TempDir
    Path dir;

    private int run(String... args) {
        return OrganizationFingerprint.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void theFingerprintDictatedByTheResponsibleIsShown() throws Exception {
        HybridPublicKey key = HybridKeyPair.generate().publicKey();
        Path file = dir.resolve("organisation.pub.json");
        OrganizationPublicKey.write(file, "chu-exemple", key);

        assertThat(run(file.toString())).isZero();

        assertThat(out.toString(StandardCharsets.UTF_8)).contains("« chu-exemple »").contains(key.shortCode());
        assertThat(err.size()).isZero();
    }

    @Test
    void anUnreadableKeyOrAMissingFileIsAnError() throws Exception {
        Path file = Files.writeString(dir.resolve("autre.json"), "{\"suite\":\"IU9\"}");

        assertThat(run(file.toString())).isEqualTo(1);
        assertThat(run(dir.resolve("absent.json").toString())).isEqualTo(1);
        assertThat(run()).as("sans fichier : usage").isEqualTo(2);

        assertThat(out.size()).as("aucune empreinte affichée").isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Erreur").contains("absent.json").contains("Usage");
    }
}
