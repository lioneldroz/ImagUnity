package com.imagunity.scenarios;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Ports d'écoute du banc, sous la plage où le système puise ceux des connexions sortantes (32768 et plus sous Linux) :
 * un serveur arrêté retrouve le sien à son redémarrage, sans qu'une connexion ait pu le prendre entre-temps.
 */
final class Ports {

    private static final int FIRST = 20_000;
    private static final int END = 32_768;

    /** Départ au hasard : deux JVM d'essais lancées ensemble ne prennent pas les mêmes ports. */
    private static int next = ThreadLocalRandom.current().nextInt(FIRST, END);

    private Ports() {
    }

    /** Port libre de la boucle locale, jamais rendu deux fois tant que la plage n'est pas épuisée. */
    static synchronized int free() {
        for (int tries = FIRST; tries < END; tries++) {
            int port = next;
            next = port + 1 < END ? port + 1 : FIRST;
            if (available(port)) {
                return port;
            }
        }
        throw new IllegalStateException("Aucun port libre entre " + FIRST + " et " + (END - 1));
    }

    private static boolean available(int port) {
        try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.isBound();
        } catch (IOException e) {
            return false;
        }
    }
}
