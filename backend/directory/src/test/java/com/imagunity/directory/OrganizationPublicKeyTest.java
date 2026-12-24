package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.HybridPublicKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Clé publique du responsable : relue à l'identique, refusée si elle est altérée, épinglée par son empreinte. */
class OrganizationPublicKeyTest {

    @TempDir
    Path dir;

    @Test
    void organizationPublicKeyRoundTrips() throws IOException {
        HybridKeyPair keys = HybridKeyPair.generate();
        Path file = dir.resolve("org.pub.json");

        OrganizationPublicKey.write(file, "chu-exemple", keys.publicKey());
        OrganizationPublicKey back = OrganizationPublicKey.read(file);

        assertThat(back.organization()).isEqualTo("chu-exemple");
        assertThat(back.shortCode()).isEqualTo(keys.publicKey().shortCode());
        assertThat(back.key().fingerprint()).isEqualTo(keys.publicKey().fingerprint());
        Files.writeString(file, Files.readString(file).replace("chu-exemple", "CHU"));
        assertThatThrownBy(() -> OrganizationPublicKey.read(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOrganizationKeyIsPinnedByItsConfirmedCode() throws Exception {
        HybridPublicKey key = HybridKeyPair.generate().publicKey();
        Path file = java.nio.file.Files.createTempDirectory("cle").resolve("organisation.pub.json");
        OrganizationPublicKey.write(file, "chu-exemple", key);

        assertThat(OrganizationPublicKey.readPinned(file, " " + key.shortCode().toLowerCase() + " ", "CODE")
                .organization()).isEqualTo("chu-exemple");
        for (String wrong : new String[] {null, "", HybridKeyPair.generate().publicKey().shortCode()}) {
            assertThatThrownBy(() -> OrganizationPublicKey.readPinned(file, wrong, "LE_REGLAGE"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining(key.shortCode())
                    .hasMessageContaining("LE_REGLAGE").hasMessageContaining("chu-exemple");
        }
    }
}
