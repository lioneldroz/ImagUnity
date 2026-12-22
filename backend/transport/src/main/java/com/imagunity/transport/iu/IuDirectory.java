package com.imagunity.transport.iu;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.HybridKemPublicKey;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.message.QueueAddress;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ce que le transport IU-T lit dans l'annuaire signé de l'organisation (spécification § 9) : clés et adresse de file
 * de chaque box. Les entrées sont déjà vérifiées (signature du responsable, validité, révocation).
 */
public interface IuDirectory {

    /**
     * Une box de l'annuaire.
     *
     * @param boxId         identifiant
     * @param displayName   nom dans l'annuaire
     * @param active        active (ni révoquée, ni expirée, ni pas encore valide)
     * @param signingKey    clés de signature
     * @param encryptionKey clés de chiffrement, ou {@code null} si l'entrée n'en porte pas
     * @param address       adresse de sa file de réception sur son relais principal ({@code transport.iu}), ou
     *                      {@code null}
     * @param addresses     adresses de ses files sur chaque relais ({@code iu}, {@code iu-2}, {@code iu-3}…), dans
     *                      l'ordre ; la première est {@code address}
     */
    record Partner(UUID boxId, String displayName, boolean active, HybridPublicKey signingKey,
                   HybridKemPublicKey encryptionKey, String address, List<String> addresses) {

        public Partner {
            addresses = addresses == null ? (address == null ? List.of() : List.of(address)) : List.copyOf(addresses);
            if (address == null && !addresses.isEmpty()) {
                address = addresses.getFirst();
            }
        }

        /** Box à une seule file. */
        public Partner(UUID boxId, String displayName, boolean active, HybridPublicKey signingKey,
                       HybridKemPublicKey encryptionKey, String address) {
            this(boxId, displayName, active, signingKey, encryptionKey, address, null);
        }
    }

    /** Clés {@code transport} des adresses de file : {@code iu}, {@code iu-2}, {@code iu-3}… */
    Pattern ADDRESS_KEY = Pattern.compile("iu(?:-([2-9]|[1-9][0-9]))?");

    Optional<Partner> partner(UUID boxId);

    /** Box dont l'entrée publie cette adresse de file. */
    Optional<Partner> byAddress(String address);

    /**
     * Relais d'une organisation partenaire où cette box (si elle en est une) dépose ses morceaux : ceux que fixe la
     * reconnaissance. Vide pour une box de l'organisation (ses relais sont ceux de la configuration).
     */
    default List<String> partnerRelays(UUID boxId) {
        return List.of();
    }

    /**
     * Motif pour lequel cette box ({@code self}) ne peut pas échanger avec l'autre (fédération : accord, périmètre,
     * relais) ; vide si l'échange est permis par l'annuaire.
     */
    default Optional<String> refusal(UUID self, UUID other) {
        return Optional.empty();
    }

    /** Vrai si ce refus tient à un annuaire en retard ou figé : sa prochaine lecture peut le lever. */
    default boolean refusalMayLift(UUID self, UUID other) {
        return false;
    }

    /** Lecture de la vue locale de l'annuaire de la box (entrées vérifiées). */
    static IuDirectory of(LocalDirectory directory, Clock clock) {
        return new IuDirectory() {
            @Override
            public Optional<Partner> partner(UUID boxId) {
                return directory.entry(boxId).map(this::partner);
            }

            @Override
            public Optional<Partner> byAddress(String address) {
                return directory.entries().stream()
                        .filter(e -> addresses(e).contains(address))
                        .findFirst().map(this::partner);
            }

            @Override
            public List<String> partnerRelays(UUID boxId) {
                return directory.partnerOf(boxId).map(r -> r.partner().relays()).orElse(List.of());
            }

            @Override
            public Optional<String> refusal(UUID self, UUID other) {
                return directory.boxRefusal(self, other);
            }

            @Override
            public boolean refusalMayLift(UUID self, UUID other) {
                return directory.refusalMayLift(self, other);
            }

            private Partner partner(BoxEntry entry) {
                List<String> all = addresses(entry);
                return new Partner(entry.boxId(), entry.displayName(),
                        entry.statusAt(clock.instant()) == BoxEntry.Status.ACTIVE, entry.signingKey(),
                        entry.encryptionKey().orElse(null), normalized(entry.transport().get(QueueAddress.DIRECTORY_KEY)),
                        all);
            }
        };
    }

    /** Adresses de file d'une entrée, valides, dans l'ordre des clés ({@code iu}, puis {@code iu-2}…). */
    private static List<String> addresses(BoxEntry entry) {
        record Keyed(int rank, String address) {
        }
        List<Keyed> keyed = new ArrayList<>();
        entry.transport().forEach((key, value) -> {
            Matcher m = ADDRESS_KEY.matcher(key);
            String address = normalized(value);
            if (m.matches() && address != null) {
                keyed.add(new Keyed(m.group(1) == null ? 1 : Integer.parseInt(m.group(1)), address));
            }
        });
        return keyed.stream().sorted(Comparator.comparingInt(Keyed::rank)).map(Keyed::address).toList();
    }

    /** Adresse sous sa forme canonique, ou {@code null} si absente ou invalide. */
    private static String normalized(String address) {
        if (address == null) {
            return null;
        }
        try {
            return QueueAddress.parse(address).toString();
        } catch (TransportException e) {
            return null;
        }
    }
}
