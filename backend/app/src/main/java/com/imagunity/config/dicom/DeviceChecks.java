package com.imagunity.config.dicom;

import com.imagunity.directory.NodeCheck;
import com.imagunity.rules.DicomRouting;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ce que la box constate des appareils DICOM de sa configuration centrale : essais de connexion des destinations,
 * connexions des sources, acceptées ou refusées. Joint au compte rendu à l'annuaire.
 */
public final class DeviceChecks {

    private static final Logger LOG = LoggerFactory.getLogger(DeviceChecks.class);

    /** Essai de connexion DICOM : vide si l'appareil répond, sinon la raison. */
    @FunctionalInterface
    public interface Echo {
        Optional<String> echo(String host, int port, String calledAet, String callingAet);
    }

    /**
     * Constat sur un appareil.
     *
     * @param tested      définition essayée en dernier (AET, adresse, port)
     * @param echoOkAt    dernier essai réussi
     * @param receivedAt  dernière connexion acceptée
     * @param refusedFrom adresse de la dernière connexion refusée
     */
    private record Seen(String tested, Instant echoAt, String echoError, Instant echoOkAt, Instant receivedAt,
                        Instant refusedAt, String refusedFrom) {

        static final Seen NONE = new Seen(null, null, null, null, null, null, null);

        /** Dernier succès : gardé tant que la destination ne change pas (une autre adresse repart de zéro). */
        Seen tested(String definition, Instant at, String error) {
            Instant okAt = error == null ? at : definition.equals(tested) ? echoOkAt : null;
            return new Seen(definition, at, error, okAt, receivedAt, refusedAt, refusedFrom);
        }

        Seen received(Instant at) {
            return new Seen(tested, echoAt, echoError, echoOkAt, at, refusedAt, refusedFrom);
        }

        Seen refused(Instant at, String from) {
            return new Seen(tested, echoAt, echoError, echoOkAt, receivedAt, at, from);
        }
    }

    /** Intervalle entre deux essais de connexion d'une même destination inchangée. */
    public static final Duration ECHO_EVERY = NodeCheck.ECHO_EVERY;

    private final Supplier<Optional<DicomRouting>> routing;
    private final Clock clock;
    private final Echo echo;
    /** Par nom de nœud. */
    private final Map<String, Seen> seen = new ConcurrentHashMap<>();

    /** @param routing configuration DICOM centrale en vigueur */
    public DeviceChecks(Supplier<Optional<DicomRouting>> routing, Clock clock, Echo echo) {
        this.routing = routing;
        this.clock = clock;
        this.echo = echo;
    }

    /** Une source s'est connectée. */
    public void received(String node) {
        Instant now = clock.instant();
        update(node, s -> s.received(now));
    }

    /** Une connexion sous l'AET d'une source a été refusée. */
    public void refused(String node, String from) {
        Instant now = clock.instant();
        update(node, s -> s.refused(now, from));
    }

    private void update(String node, UnaryOperator<Seen> change) {
        seen.compute(node, (k, s) -> change.apply(s == null ? Seen.NONE : s));
    }

    /**
     * Essaie la connexion (C-ECHO) de chaque destination de la configuration en vigueur : une destination nouvelle ou
     * modifiée tout de suite, les autres toutes les {@link #ECHO_EVERY}. La box se présente sous son AET.
     *
     * @param force essaie toutes les destinations tout de suite (demande d'essai du responsable)
     * @return nombre d'essais faits
     */
    public int checkDestinations(boolean force) {
        Optional<DicomRouting> d = routing.get();
        if (d.isEmpty()) {
            return 0;
        }
        String aet = d.get().aet();
        if (aet == null) {
            return 0; // sans AET de la box, rien à essayer : la restitution le signale
        }
        Instant now = clock.instant();
        int done = 0;
        for (DicomRouting.Node node : d.get().nodes().values()) {
            if (!node.destination() || node.host() == null || node.port() == null) {
                continue;
            }
            String definition = node.aet() + "@" + node.host() + ":" + node.port() + " par " + aet;
            Seen o = seen.getOrDefault(node.name(), Seen.NONE);
            if (!force && definition.equals(o.tested()) && o.echoAt() != null
                    && now.isBefore(o.echoAt().plus(ECHO_EVERY))) {
                continue;
            }
            Optional<String> error = echo.echo(node.host(), node.port(), node.aet(), aet);
            error.ifPresentOrElse(e -> LOG.warn("Appareil « {} » ({}) : essai de connexion en échec : {}", node.name(),
                    definition, e), () -> LOG.debug("Appareil « {} » : C-ECHO réussi", node.name()));
            Instant at = clock.instant();
            update(node.name(), p -> p.tested(definition, at, error.orElse(null)));
            done++;
        }
        return done;
    }

    /** État des appareils de la configuration en vigueur, pour le compte rendu à l'annuaire. */
    public List<NodeCheck> checks() {
        Optional<DicomRouting> d = routing.get();
        if (d.isEmpty()) {
            return List.of();
        }
        List<NodeCheck> list = new ArrayList<>();
        for (DicomRouting.Node node : d.get().nodes().values()) {
            Seen o = seen.getOrDefault(node.name(), Seen.NONE);
            boolean tested = node.destination() && o.tested() != null;
            list.add(new NodeCheck(node.name(), tested ? o.echoAt() : null,
                    tested ? o.echoError() : null, node.source() ? o.receivedAt() : null,
                    node.source() ? o.refusedAt() : null, node.source() ? o.refusedFrom() : null,
                    tested ? o.echoOkAt() : null));
        }
        return list;
    }
}
