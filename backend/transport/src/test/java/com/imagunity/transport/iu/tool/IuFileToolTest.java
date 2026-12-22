package com.imagunity.transport.iu.tool;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.directory.KeyFiles;
import com.imagunity.protocol.ChunkLayout;
import com.imagunity.transport.iu.relay.RelayHarness;
import com.imagunity.transport.iu.relay.Retry;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Outil en ligne de commande contre un vrai relais (données synthétiques). */
class IuFileToolTest {

    @TempDir
    Path dir;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Retry quick = new Retry(Duration.ofSeconds(3), Duration.ofSeconds(1), d -> { });

    @BeforeAll
    static void startRelay() throws Exception {
        RelayHarness.start();
    }

    @Test
    void commandLineToolSendsReceivesAndResumes() throws Exception {
        Path keys = dir.resolve("box.json");
        KeyFiles.writePrivate(keys, RelayHarness.A_KEYS, "phrase de la box d'essai".toCharArray());
        Files.writeString(Path.of(keys + ".id"), RelayHarness.A.toString());
        byte[] content = new byte[ChunkLayout.MIB + 99];
        new Random(content.length).nextBytes(content);
        Path packet = Files.write(dir.resolve("groupe-1-of-1.tar.zst.iu1"), content);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        IuFileTool tool = new IuFileTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                Map.of("IMAGUNITY_PHRASE_BOX", "phrase de la box d'essai"), http, quick);
        Path state = dir.resolve("etat.json");
        Path description = dir.resolve("description.json");
        String[] send = {"envoyer", "--relais", RelayHarness.relayUrl.toString(), "--cles", keys.toString(), "--fichier",
            packet.toString(), "--etat", state.toString(), "--description", description.toString(), "--morceau-mio",
            "1"};

        assertThat(tool.run(send)).as(err.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Morceaux créés sur le relais : 2")
                .contains("Fichier téléversé");
        assertThat(tool.run(send)).as("reprise d'un envoi terminé").isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Reprise : 2 morceau(x) déjà téléversé(s)");

        Path received = dir.resolve("recu.iu1");
        Files.writeString(Path.of(received + ".fait"), "\n");
        assertThat(tool.run(new String[] {"recevoir", "--description", description.toString(), "--sortie",
            received.toString()})).as(err.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(Files.readAllBytes(received)).isEqualTo(Files.readAllBytes(packet));
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Fichier reçu et vérifié").contains("Reprise : 0");

        assertThat(tool.run(new String[0])).isEqualTo(2);
        assertThat(tool.run(new String[] {"inconnue", "--a", "b"})).isEqualTo(2);
        assertThat(tool.run(new String[] {"envoyer", "--relais"})).isEqualTo(2);
        assertThat(tool.run(new String[] {"envoyer", "relais", "x"})).isEqualTo(2);
        assertThat(tool.run(new String[] {"recevoir", "--sortie", "x"})).isEqualTo(2);
        assertThat(tool.run(new String[] {"recevoir", "--description", dir.resolve("absente").toString(),
            "--sortie", "x"})).isEqualTo(1);
    }

    @Test
    void commandLineToolCreatesSendsAndReceives() throws Exception {
        String phrase = "phrase des box d'essai";
        Path a = dir.resolve("a.json");
        Path b = dir.resolve("b.json");
        KeyFiles.writePrivate(a, RelayHarness.A_KEYS, phrase.toCharArray());
        KeyFiles.writeEncryptionPrivate(Path.of(a + ".chiffrement"), RelayHarness.A_KEM, phrase.toCharArray());
        Files.writeString(Path.of(a + ".id"), RelayHarness.A.toString());
        KeyFiles.writePrivate(b, RelayHarness.B_KEYS, phrase.toCharArray());
        KeyFiles.writeEncryptionPrivate(Path.of(b + ".chiffrement"), RelayHarness.B_KEM, phrase.toCharArray());
        Files.writeString(Path.of(b + ".id"), RelayHarness.B.toString());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        IuFileTool tool = new IuFileTool(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), Map.of("IMAGUNITY_PHRASE_BOX", phrase), http, quick);
        Path queue = dir.resolve("file-b.json");

        assertThat(tool.run(new String[] {"file-creer", "--relais", RelayHarness.relayUrl.toString(), "--cles",
            b.toString(), "--sortie", queue.toString()})).as(err.toString(StandardCharsets.UTF_8)).isZero();
        String address = out.toString(StandardCharsets.UTF_8).replaceAll("(?s).*annuaire : ", "").strip();
        assertThat(tool.run(new String[] {"message-envoyer", "--adresse", address, "--cles", a.toString(),
            "--destinataire-box", RelayHarness.B.toString(), "--destinataire-chiffrement", b + ".chiffrement",
            "--type", "ping", "--corps", "bonjour B"}))
                .as(err.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(tool.run(new String[] {"message-relever", "--file", queue.toString(), "--cles", b.toString(),
            "--annuaire", RelayHarness.directoryUrl.toString(), "--organisation", RelayHarness.organizationKey.toString(),
            "--attente", "0"})).as(err.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Reçu de " + RelayHarness.A + " : ping « bonjour B »")
                .contains("1 message(s) relevé(s)");
    }
}
