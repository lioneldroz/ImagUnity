package com.imagunity.directory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/** Lecture d'un flux d'événements (Server-Sent Events) de l'annuaire. */
final class EventStream {

    /** Plus longue ligne admise. */
    static final int MAX_LINE = 4096;

    /** Plus long texte d'événement admis : un simple signal de réveil. */
    static final int MAX_EVENT = 16 * MAX_LINE;

    private EventStream() {
    }

    /** Lit les événements jusqu'à la fin du flux, coupé s'il reste muet plus longtemps que {@code idle}. */
    static void read(InputStream in, Duration idle, BiConsumer<String, String> onEvent) throws IOException {
        AtomicLong last = new AtomicLong(System.nanoTime());
        long limit = idle.toNanos();
        Thread watchdog = Thread.ofVirtual().name("annuaire-evenements-veille").start(() -> {
            try {
                while (System.nanoTime() - last.get() < limit) {
                    Thread.sleep(Math.max(1, Math.min(limit / 3, 10_000_000_000L) / 1_000_000));
                }
                in.close(); // coupure silencieuse : la lecture s'arrête, l'appelant rouvre le flux
            } catch (InterruptedException | IOException e) {
                // flux terminé normalement
            }
        });
        try {
            read(in, onEvent, () -> last.set(System.nanoTime()));
        } finally {
            watchdog.interrupt();
        }
    }

    /**
     * Lit des événements {@code event:} / {@code data:} séparés par une ligne vide ; les commentaires sont ignorés.
     *
     * @param activity appelé à chaque octet reçu
     */
    static void read(InputStream in, BiConsumer<String, String> onEvent, Runnable activity) throws IOException {
        String event = "message";
        StringBuilder data = new StringBuilder();
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            activity.run();
            if (c != '\n') {
                if (c != '\r') {
                    if (line.length() >= MAX_LINE) {
                        throw new IOException("ligne d'événement trop longue");
                    }
                    line.append((char) c);
                }
                continue;
            }
            String text = new String(line.toString().getBytes(StandardCharsets.ISO_8859_1),
                    StandardCharsets.UTF_8);
            line.setLength(0);
            if (text.isEmpty()) {
                if (!data.isEmpty() || !event.equals("message")) {
                    onEvent.accept(event, data.toString());
                }
                event = "message";
                data.setLength(0);
            } else if (text.startsWith("event:")) {
                event = text.substring(6).strip();
            } else if (text.startsWith("data:")) {
                if (data.length() + text.length() > MAX_EVENT) {
                    throw new IOException("événement trop long");
                }
                if (!data.isEmpty()) {
                    data.append('\n');
                }
                data.append(text.substring(5).strip());
            }
        }
    }
}
