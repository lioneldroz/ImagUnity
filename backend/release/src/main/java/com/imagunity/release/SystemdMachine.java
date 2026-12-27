package com.imagunity.release;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Machine dont la box est un service systemd. Le compte des mises à jour peut la redémarrer, et rien d'autre (règle
 * polkit 50-imagunity-maj.rules).
 *
 * <p>Lit {@code SERVER_ADDRESS}, {@code IMAGUNITY_HTTP_PORT} et {@code IMAGUNITY_DICOM_PORT} (box.env).
 */
final class SystemdMachine implements BoxMachine {

    private static final String BOX = "imagunity-box.service";
    private static final Duration ANSWER = Duration.ofSeconds(5);
    /** État d'une connexion établie, dans {@code /proc/net/tcp}. */
    private static final String ESTABLISHED = "01";

    private final URI health;
    private final String dicomPort;
    private final String systemctl;
    private final Path network;
    private final HttpClient http;

    SystemdMachine(Map<String, String> environment) {
        this(environment, "systemctl", Path.of("/proc/net"));
    }

    /**
     * @param systemctl commande de systemd
     * @param network   dossier des tables de connexions, {@code tcp} et {@code tcp6}
     */
    SystemdMachine(Map<String, String> environment, String systemctl, Path network) {
        this.health = health(value(environment, "SERVER_ADDRESS", "127.0.0.1"),
                port(environment, "IMAGUNITY_HTTP_PORT", 8080));
        this.dicomPort = String.format("%04X", port(environment, "IMAGUNITY_DICOM_PORT", 11112));
        this.systemctl = systemctl;
        this.network = network;
        // Sans mandataire : celui qui mène au site central ne concerne pas la box, sur cette machine.
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(ANSWER)
                .proxy(HttpClient.Builder.NO_PROXY).build();
    }

    /**
     * Une adresse IPv6 s'écrit entre crochets dans l'URL, et une écoute sur toutes les adresses se joint par la boucle
     * locale.
     */
    static URI health(String address, int port) {
        String host = switch (address) {
            case "0.0.0.0" -> "127.0.0.1";
            case "::" -> "[::1]";
            default -> address.contains(":") ? "[" + address + "]" : address;
        };
        try {
            return URI.create("http://" + host + ":" + port + "/actuator/health");
        } catch (IllegalArgumentException e) {
            throw new ReleaseException("SERVER_ADDRESS invalide : " + address, e);
        }
    }

    private static String value(Map<String, String> environment, String name, String byDefault) {
        String value = environment.get(name);
        return value == null || value.isBlank() ? byDefault : value.strip();
    }

    private static int port(Map<String, String> environment, String name, int byDefault) {
        String value = value(environment, name, Integer.toString(byDefault));
        try {
            return new InetSocketAddress(Integer.parseInt(value)).getPort();
        } catch (IllegalArgumentException e) {
            throw new ReleaseException(name + " invalide : " + value, e);
        }
    }

    @Override
    public boolean answers() {
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(
                HttpRequest.newBuilder(health).timeout(ANSWER).build(), HttpResponse.BodyHandlers.ofString());
        try {
            // Délai pour la réponse entière : celui de la requête s'arrête aux en-têtes.
            HttpResponse<String> response = answer.get(ANSWER.toMillis(), TimeUnit.MILLISECONDS);
            return response.statusCode() == 200 && response.body().contains("\"UP\"");
        } catch (ExecutionException e) {
            return false; // arrêtée, ou pas encore prête
        } catch (TimeoutException e) {
            answer.cancel(true);
            return false;
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    @Override
    public boolean stopped() {
        try {
            // Entre deux tentatives de démarrage, systemd la dit « activating » ; en échec, « failed ».
            String state = run("show", "--property=ActiveState", "--value", BOX);
            return state.equals("inactive") || state.equals("deactivating");
        } catch (IOException e) {
            return false; // état inconnu : la surveillance continue
        }
    }

    @Override
    public void restart() throws IOException {
        run("--no-ask-password", "restart", BOX);
    }

    private String run(String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(systemctl));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        try {
            if (process.waitFor() != 0) {
                throw new IOException(String.join(" ", command) + " : " + output);
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
        return output;
    }

    /**
     * Lu dans {@code /proc}, sans droit particulier : chaque ligne donne le numéro, l'adresse locale
     * ({@code adresse:port} en hexadécimal), l'adresse distante et l'état. La box ferme elle-même une association sans
     * échange depuis 2 minutes.
     */
    @Override
    public int receptions() throws IOException {
        int open = 0;
        for (String table : List.of("tcp", "tcp6")) {
            try (Stream<String> lines = Files.lines(network.resolve(table), StandardCharsets.US_ASCII)) {
                open += (int) lines.map(line -> line.strip().split("\\s+"))
                        .filter(f -> f.length > 3 && f[3].equals(ESTABLISHED) && f[1].endsWith(":" + dicomPort))
                        .count();
            } catch (NoSuchFileException e) {
                // machine sans IPv6
            }
        }
        return open;
    }

    @Override
    public Duration uptime() {
        return Duration.ofNanos(System.nanoTime());
    }

    @Override
    public void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    private static ReleaseException interrupted(InterruptedException cause) {
        Thread.currentThread().interrupt();
        return new ReleaseException("Lanceur interrompu", cause);
    }
}
