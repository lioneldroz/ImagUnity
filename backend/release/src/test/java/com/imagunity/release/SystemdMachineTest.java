package com.imagunity.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Machine de la box : état de santé, commandes systemd, connexions DICOM. */
class SystemdMachineTest {

    @TempDir
    Path dir;

    private final Map<String, String> environment = new HashMap<>();

    /** Fausse commande systemctl : note ses arguments, puis exécute ce script. */
    private SystemdMachine machine(String script) throws IOException {
        Path command = dir.resolve("systemctl");
        Files.writeString(command, "#!/bin/sh\necho \"$*\" >> " + dir.resolve("appels") + "\n" + script + "\n");
        Files.setPosixFilePermissions(command, PosixFilePermissions.fromString("rwx------"));
        return new SystemdMachine(environment, command.toString(), dir);
    }

    @Test
    void theBoxAnswersOnlyWhenItSaysItIsUp() throws IOException {
        int[] status = {200};
        String[] body = {"{\"status\":\"UP\"}"};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health", exchange -> {
            exchange.sendResponseHeaders(status[0], 0);
            exchange.getResponseBody().write(body[0].getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        environment.put("SERVER_ADDRESS", "0.0.0.0");
        environment.put("IMAGUNITY_HTTP_PORT", Integer.toString(server.getAddress().getPort()));
        SystemdMachine machine = machine("");
        try {
            assertThat(machine.answers()).isTrue();
            status[0] = 503;
            assertThat(machine.answers()).isFalse();
            status[0] = 200;
            body[0] = "{\"status\":\"DOWN\"}";
            assertThat(machine.answers()).isFalse();
        } finally {
            server.stop(0);
        }
        assertThat(machine.answers()).as("arrêtée").isFalse();
    }

    @Test
    void theAddressIsTheOneTheBoxListensTo() {
        assertThat(SystemdMachine.health("192.168.1.78", 8080)).hasToString("http://192.168.1.78:8080/actuator/health");
        assertThat(SystemdMachine.health("::", 80)).hasToString("http://[::1]:80/actuator/health");
        assertThat(SystemdMachine.health("fd00::7", 80)).hasToString("http://[fd00::7]:80/actuator/health");
        assertThatThrownBy(() -> SystemdMachine.health("pas une adresse", 80)).isInstanceOf(ReleaseException.class);
    }

    @Test
    void onlyABoxStoppedOnPurposeIsStopped() throws IOException {
        assertThat(machine("echo inactive").stopped()).isTrue();
        assertThat(machine("echo deactivating").stopped()).isTrue();
        assertThat(machine("echo activating").stopped()).isFalse();
        assertThat(machine("echo failed").stopped()).isFalse();
        assertThat(machine("echo inactive; exit 1").stopped()).as("état inconnu").isFalse();
    }

    @Test
    void aRefusedRestartIsAnError() throws IOException {
        machine("").restart();
        assertThat(dir.resolve("appels")).hasContent("--no-ask-password restart imagunity-box.service");
        assertThatThrownBy(() -> machine("echo Access denied >&2; exit 4").restart()).isInstanceOf(IOException.class)
                .hasMessageContaining("Access denied");
    }

    @Test
    void onlyOpenConnectionsToTheDicomPortCount() throws IOException {
        String header = "  sl  local_address rem_address   st tx_queue rx_queue\n";
        Files.writeString(dir.resolve("tcp"), header
                + "   0: 0100007F:2B68 00000000:0000 0A 00000000:00000000\n"   // écoute
                + "   1: 0100007F:2B68 0100007F:C350 01 00000000:00000000\n"   // envoi en cours
                + "   2: 0100007F:C350 0100007F:2B68 01 00000000:00000000\n"   // son autre bout
                + "   3: 0100007F:2B68 0100007F:C351 06 00000000:00000000\n"); // terminée
        SystemdMachine machine = machine("");
        assertThat(machine.receptions()).as("sans IPv6").isEqualTo(1);
        Files.writeString(dir.resolve("tcp6"), header + "   0: 0000000000000000FFFF00000100007F:2B68 "
                + "0000000000000000FFFF00000200007F:C352 01 00000000:00000000\n");
        assertThat(machine.receptions()).isEqualTo(2);
        environment.put("IMAGUNITY_DICOM_PORT", "104");
        assertThat(machine("").receptions()).isZero();
    }
}
