package com.imagunity.config.dicom;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.orchestration.PairingService;
import com.imagunity.rules.DicomRouting;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Appairage automatique des box désignées par une route sortante de la configuration centrale, comme depuis la console
 * (box active, échange permis par l'annuaire et les accords).
 */
public final class AutomaticPairing {

    private static final Logger LOG = LoggerFactory.getLogger(AutomaticPairing.class);

    /** Délai avant de redemander l'appairage d'une même box. */
    public static final Duration RETRY = Duration.ofMinutes(10);

    private final Supplier<Optional<DicomRouting>> routing;
    private final PeerRepository peers;
    private final LocalDirectory directory;
    private final UUID self;
    private final PairingService pairing;
    private final String addressKind;
    private final Clock clock;
    /** Dernière demande, par box. */
    private final Map<UUID, Instant> attempts = new ConcurrentHashMap<>();

    /**
     * @param routing     configuration DICOM centrale en vigueur
     * @param addressKind clé de l'adresse de contact dans les entrées d'annuaire ({@code iu})
     */
    public AutomaticPairing(Supplier<Optional<DicomRouting>> routing, PeerRepository peers, LocalDirectory directory,
                     UUID self, PairingService pairing, String addressKind, Clock clock) {
        this.routing = routing;
        this.peers = peers;
        this.directory = directory;
        this.self = self;
        this.pairing = pairing;
        this.addressKind = addressKind;
        this.clock = clock;
    }

    /**
     * Demande l'appairage de chaque box désignée par une route sortante et pas encore appairée, au plus une fois
     * toutes les {@link #RETRY} pour chacune. Une box qui ne répond pas ne retarde pas les autres.
     */
    public void pairMissing() {
        Optional<DicomRouting> d = routing.get();
        if (d.isEmpty()) {
            return;
        }
        List<Peer> paired = peers.findAll();
        Set<String> names = paired.stream().map(Peer::name).collect(Collectors.toCollection(HashSet::new));
        Instant now = clock.instant();
        for (UUID box : d.get().outgoingBoxes()) {
            Instant last = attempts.get(box);
            if (box.equals(self) || paired.stream().anyMatch(p -> box.equals(p.boxId()))
                    || last != null && now.isBefore(last.plus(RETRY))) {
                continue;
            }
            directory.entry(box).filter(e -> e.statusAt(now) == BoxEntry.Status.ACTIVE).ifPresent(entry -> {
                attempts.put(box, now);
                pair(entry, names);
            });
        }
    }

    /** @param names noms de contact déjà pris, complétés par celui de cette box */
    private void pair(BoxEntry entry, Set<String> names) {
        Optional<String> refusal = directory.boxRefusal(self, entry.boxId());
        String address = entry.transport().get(addressKind);
        if (refusal.isPresent() || address == null) {
            LOG.warn("Route vers « {} » : appairage impossible ({})", entry.displayName(),
                    refusal.orElse("pas d'adresse de contact publiée"));
            return;
        }
        String name = uniqueName(entry.displayName(), names);
        try {
            pairing.join(name, address, entry.boxId());
            names.add(name);
            LOG.info("Route vers « {} » : appairage automatique demandé (contact « {} »)", entry.displayName(), name);
        } catch (RuntimeException e) {
            LOG.warn("Route vers « {} » : appairage en échec ({})", entry.displayName(), e.getMessage());
        }
    }

    /** Nom de contact tiré du nom de la box dans l'annuaire : lettres sans accents, chiffres et tirets. */
    public static String uniqueName(String displayName, Set<String> taken) {
        String base = Normalizer.normalize(displayName == null ? "" : displayName, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replaceAll("[^A-Za-z0-9_-]+", "-").replaceAll("^-+|-+$", "")
                .toLowerCase(Locale.ROOT);
        if (base.isEmpty()) {
            base = "box";
        }
        base = base.length() > 56 ? base.substring(0, 56) : base;
        String name = base;
        for (int i = 2; taken.contains(name) || PairingService.reserved(name); i++) {
            name = base + "-" + i;
        }
        return name;
    }
}
