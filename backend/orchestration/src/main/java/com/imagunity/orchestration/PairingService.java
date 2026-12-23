package com.imagunity.orchestration;

import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportPort;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Appairage des box par l'annuaire.
 *
 * <ol>
 *   <li>L'opérateur de la box A choisit une box active de l'annuaire et le nom sous lequel elle sera enregistrée
 *       ({@code box-b}) ; A se connecte à l'adresse de contact que publie son entrée ({@link #join}) ;</li>
 *   <li>à la connexion, A enregistre le partenaire sous le nom choisi par <b>son</b> opérateur ;</li>
 *   <li>en face, la connexion entrante est enregistrée comme partenaire provisoire {@code attente-<n>} : elle n'est
 *       autorisée à rien tant que la poignée de main signée ne l'a pas liée à une box active de l'annuaire, qui la
 *       nomme alors (voir {@link PeerHandshake}).</li>
 * </ol>
 * Le nom vient de l'opérateur local ou de l'annuaire, jamais du profil annoncé par le partenaire. Plusieurs
 * appairages peuvent être en cours à la fois ; chacun expire après le délai configuré.
 */
public final class PairingService {

    private static final System.Logger LOG = System.getLogger(PairingService.class.getName());

    /**
     * Appairage demandé par l'opérateur.
     *
     * @param expectedBox box visée (d'après l'annuaire), ou {@code null} si le transport ne l'authentifie pas
     */
    private record Pending(String name, Instant since, UUID expectedBox) {
    }

    /** Préfixe des partenaires provisoires (connexion entrante pas encore vérifiée par l'annuaire). */
    public static final String PROVISIONAL_PREFIX = "attente-";
    private static final Pattern RESERVED = Pattern.compile(PROVISIONAL_PREFIX + "[0-9]+");

    private final PeerRepository peers;
    private final TransportPort transport;
    private final Clock clock;
    private final Duration pendingTimeout;
    /** Appairages demandés, par box visée ({@code null} : transport qui n'authentifie pas les box). */
    private final Map<UUID, Pending> pending = new HashMap<>();

    public PairingService(PeerRepository peers, TransportPort transport, Clock clock, Duration pendingTimeout) {
        this.peers = peers;
        this.transport = transport;
        this.clock = clock;
        this.pendingTimeout = pendingTimeout;
    }

    public void start() {
        transport.addListener(this::onTransportEvent);
    }

    /**
     * Se connecte à la box {@code expectedBox} de l'annuaire, qui publie {@code address} : seule une connexion de cette
     * box, authentifiée par le transport, reçoit le nom choisi.
     */
    public synchronized void join(String name, String address, UUID expectedBox) {
        Peer.requireValidName(name);
        if (reserved(name)) {
            throw new IllegalArgumentException(
                    "Nom de partenaire réservé aux connexions pas encore vérifiées : " + name);
        }
        requireFree(name, expectedBox);
        // Avant l'appel : la connexion peut être signalée avant son retour.
        pending.put(expectedBox, new Pending(name, clock.instant(), expectedBox));
        try {
            transport.connect(address);
        } catch (RuntimeException e) {
            pending.remove(expectedBox);
            throw e;
        }
        LOG.log(Level.INFO, "Connexion demandée pour le partenaire {0}", name);
    }

    /** Vrai pour un nom réservé aux connexions pas encore vérifiées ({@code attente-<n>}). */
    public static boolean reserved(String name) {
        return RESERVED.matcher(name).matches();
    }

    /** Un partenaire enregistré sous un nom déjà pris remplacerait l'autre, qui serait perdu. */
    private void requireFree(String name, UUID expectedBox) {
        Optional<UUID> holder = peers.findByName(name).flatMap(peer -> peer.boxId() != null
                ? Optional.of(peer.boxId()) : transport.authenticatedBox(new PeerId(peer.transportPeerId())));
        boolean reserved = pending.values().stream().filter(this::current)
                .anyMatch(p -> p.name().equals(name) && !Objects.equals(p.expectedBox(), expectedBox));
        if (reserved || holder.isPresent() && !holder.get().equals(expectedBox)) {
            throw new IllegalStateException("Nom de partenaire déjà utilisé par une autre box : " + name);
        }
    }

    /** Vrai si un appairage au moins est en cours (pas encore abouti ni expiré). */
    synchronized boolean busy() {
        return pending.values().stream().anyMatch(this::current);
    }

    private boolean current(Pending request) {
        return !request.since().plus(pendingTimeout).isBefore(clock.instant());
    }

    /** L'appairage demandé que cette connexion fait aboutir, s'il y en a un. */
    private Optional<Pending> expected(PeerId peer) {
        pending.values().removeIf(request -> !current(request));
        if (pending.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(transport.authenticatedBox(peer).map(pending::get).orElse(pending.get(null)));
    }

    public List<Peer> peers() {
        return peers.findAll();
    }

    private static String provisionalName(long transportPeerId) {
        return PROVISIONAL_PREFIX + transportPeerId;
    }

    /**
     * Vrai pour une connexion entrante pas encore vérifiée par l'annuaire. Le nom entier compte, et pas son seul
     * préfixe : un opérateur peut avoir nommé un partenaire « attente-nord ».
     */
    static boolean isProvisional(Peer peer) {
        return peer.name().equals(provisionalName(peer.transportPeerId()));
    }

    synchronized void onTransportEvent(TransportEvent event) {
        if (!(event instanceof TransportEvent.PeerConnected connected)) {
            return;
        }
        long peerId = connected.peer().value();
        Instant now = clock.instant();
        Optional<Pending> expected = expected(connected.peer());
        Optional<Peer> known = peers.findByTransportPeerId(peerId);
        if (known.isPresent()) {
            if (expected.isPresent()) {
                complete(expected.get(), known.get());
            }
            return;
        }
        if (expected.isEmpty()) {
            String name = provisionalName(peerId);
            peers.save(new Peer(name, peerId, connected.displayName(), now));
            LOG.log(Level.INFO, "Connexion de {0} enregistrée comme {1}, en attente de vérification par l''annuaire",
                    connected.displayName(), name);
            return;
        }
        String name = expected.get().name();
        peers.save(new Peer(name, peerId, connected.displayName(), now));
        LOG.log(Level.INFO, "Partenaire {0} appairé (profil annoncé : {1})", name, connected.displayName());
        pending.remove(expected.get().expectedBox());
    }

    /** L'appairage demandé aboutit à un contact déjà connu. */
    private void complete(Pending request, Peer known) {
        if (isProvisional(known)) {
            // Contact provisoire : la box attendue prend le nom choisi par l'opérateur.
            peers.delete(known.name());
            peers.save(new Peer(request.name(), known.transportPeerId(), known.displayName(), known.pairedAt(),
                    known.boxId()));
            LOG.log(Level.INFO, "Partenaire {0} appairé (contact {1} renommé)", request.name(), known.name());
        } else if (request.expectedBox() == null) {
            return; // simple reconnexion, peut-être pas de la box visée
        } else {
            LOG.log(Level.INFO, "Partenaire {0} déjà appairé : il garde son nom", known.name());
        }
        pending.remove(request.expectedBox());
    }
}
