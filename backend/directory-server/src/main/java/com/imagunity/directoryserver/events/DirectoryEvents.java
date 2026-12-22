package com.imagunity.directoryserver.events;

import com.imagunity.directoryserver.common.Times;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Flux de réveil des box (Server-Sent Events). Chaque box en ouvre un vers l'annuaire ; l'annuaire y signale, sans
 * rien affirmer, qu'il y a du neuf :
 * <ul>
 *   <li>{@code ouvert} : le flux est ouvert (la box le note dans son journal) ;</li>
 *   <li>{@code essai} (texte : identifiant de la box) : une demande d'essai de connexion vient d'être déposée ;</li>
 *   <li>{@code publication} (texte : {@code entrees}, {@code configurations} ou {@code reconnaissances}) : une
 *       entrée, une révocation, une configuration ou une reconnaissance vient d'être publiée.</li>
 * </ul>
 * La box relit alors l'annuaire et vérifie elle-même les documents signés : un signal faux ne fait qu'avancer une
 * lecture. Les changements sont repérés dans la base, toutes les secondes : plusieurs instances du service d'annuaire
 * réveillent ainsi toutes les box, quelle que soit l'instance qui a reçu la publication. Un battement toutes les 25 s
 * garde le flux ouvert à travers les proxys ; chaque flux est fermé au bout de 10 minutes, et la box le rouvre.
 */
@Component
public class DirectoryEvents implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(DirectoryEvents.class);
    static final Duration TIMEOUT = Duration.ofMinutes(10);
    static final Duration HEARTBEAT = Duration.ofSeconds(25);
    static final Duration POLL = Duration.ofSeconds(1);
    /** Recul du relevé des demandes d'essai : deux dépôts peuvent se croiser, sur deux instances du service. */
    static final Duration OVERLAP = Duration.ofMinutes(1);
    /** Plus de flux ouverts à la fois : au-delà, refus (503) ; une box sans flux garde sa lecture périodique. */
    static final int MAX_LISTENERS = 5000;

    /** Trop de flux ouverts. */
    public static final class TooManyListeners extends RuntimeException {
        TooManyListeners() {
            super("Trop de flux d'événements ouverts : la box garde sa lecture périodique");
        }
    }

    private final JdbcClient jdbc;
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final int maxListeners;
    private ScheduledExecutorService scheduler;
    /** État du relevé précédent ; {@code null} avant le premier. */
    private Long entries;
    private Long configurations;
    private Long recognitions;
    private Map<UUID, Instant> tests;
    /** Date de la plus récente demande d'essai relevée. */
    private Instant newestTest = Instant.EPOCH;

    @Autowired
    public DirectoryEvents(DataSource dataSource) {
        this(dataSource, MAX_LISTENERS);
    }

    DirectoryEvents(DataSource dataSource, int maxListeners) {
        this.jdbc = JdbcClient.create(dataSource);
        this.maxListeners = maxListeners;
    }

    /** Ouvre un flux pour une box. */
    public SseEmitter subscribe() {
        if (emitters.size() >= maxListeners) {
            throw new TooManyListeners();
        }
        SseEmitter emitter = new SseEmitter(TIMEOUT.toMillis());
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> {
            emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(e -> emitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name("ouvert").data("flux de réveil"));
        } catch (IOException | IllegalStateException e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    /** Une demande d'essai vient d'être déposée ici : signalée sans attendre le prochain relevé. */
    void testRequested(UUID boxId) {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.execute(this::poll);
        }
    }

    /** Nombre de flux ouverts. */
    int listeners() {
        return emitters.size();
    }

    /**
     * Relève les changements dans la base depuis le relevé précédent et les signale. Les dates de publication ne
     * suffisent pas à les repérer : elles sont prises avant l'écriture, et deux publications qui se croisent ne
     * deviennent pas visibles dans l'ordre de leurs dates. Rien n'est jamais effacé de ces trois tables : le numéro
     * d'ordre des entrées (tiré sous le verrou des publications) et le nombre des autres documents, eux, changent à
     * chaque publication.
     */
    synchronized void poll() {
        try {
            entries = changed("entrees", entries, "SELECT COALESCE(MAX(seq), 0) FROM box_entry");
            configurations = changed("configurations", configurations, "SELECT COUNT(*) FROM configuration_document");
            recognitions = changed("reconnaissances", recognitions, "SELECT COUNT(*) FROM recognition");
            pollTests();
        } catch (RuntimeException ex) {
            LOG.debug("Relevé des changements pour les flux d'événements : {}", ex.getMessage());
        }
    }

    /** Signale une publication si l'état lu n'est plus {@code previous} (jamais au premier relevé). */
    private Long changed(String what, Long previous, String state) {
        Long current = jdbc.sql(state).query(Long.class).single();
        if (previous != null && !previous.equals(current)) {
            send("publication", what);
        }
        return current;
    }

    /** Demandes d'essai : une par box, remplacée à chaque nouvelle ; relues avec un recul de {@link #OVERLAP}. */
    private void pollTests() {
        Map<UUID, Instant> recent = new HashMap<>();
        jdbc.sql("SELECT box_id, received_at FROM test_request WHERE received_at > ?")
                .param(Times.utc(newestTest.minus(OVERLAP)))
                .query((rs, n) -> recent.put(rs.getObject("box_id", UUID.class),
                        Times.instant(rs.getObject("received_at", OffsetDateTime.class)))).list();
        Map<UUID, Instant> known = tests;
        tests = recent;
        for (Map.Entry<UUID, Instant> test : recent.entrySet()) {
            if (known != null && !test.getValue().equals(known.get(test.getKey()))) {
                send("essai", test.getKey().toString());
            }
            if (test.getValue().isAfter(newestTest)) {
                newestTest = test.getValue();
            }
        }
    }

    /** Envoie un signal à toutes les box à l'écoute. */
    void send(String name, String data) {
        for (SseEmitter emitter : List.copyOf(emitters)) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
    }

    void heartbeat() {
        for (SseEmitter emitter : List.copyOf(emitters)) {
            try {
                emitter.send(SseEmitter.event().comment("battement"));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
    }

    @Override
    public synchronized void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("annuaire-evenements")
                .daemon().factory());
        scheduler.execute(this::poll); // état initial : rien n'est signalé de ce qui existe déjà
        scheduler.scheduleWithFixedDelay(this::poll, POLL.toMillis(), POLL.toMillis(), TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::heartbeat, HEARTBEAT.toMillis(), HEARTBEAT.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        // Fermés avant l'arrêt du serveur web, qui sinon attendrait leur fin : les box rouvriront leur flux.
        for (SseEmitter emitter : List.copyOf(emitters)) {
            emitter.complete();
        }
        emitters.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }
}
