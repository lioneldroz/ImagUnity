package com.imagunity.directory;

import com.imagunity.crypto.Digests;
import com.imagunity.crypto.TrustException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Plus haut numéro d'émission vu pour chaque box : une entrée de numéro inférieur est un retour en arrière (un
 * annuaire compromis qui resservirait l'entrée d'avant une révocation). La box le garde en base (étape C).
 */
public interface SerialMemory {

    OptionalLong highest(UUID boxId);

    void record(UUID boxId, long serial);

    /**
     * Empreinte du contenu de l'entrée retenue au plus haut numéro, si elle est connue : une autre entrée du même
     * numéro est refusée (deux documents signés du même numéro ne peuvent pas être servis tour à tour).
     */
    default Optional<String> digest(UUID boxId) {
        return Optional.empty();
    }

    /** Retient le numéro et, s'il devient le plus haut ou s'il n'en avait pas, l'empreinte de son contenu. */
    default void record(UUID boxId, long serial, String digest) {
        record(boxId, serial);
    }

    /**
     * Contrôle le numéro d'un document dont la signature est déjà vérifiée, puis le retient : ni plus ancien que le
     * dernier vu, ni de même numéro avec un autre contenu.
     *
     * @param payload  contenu signé
     * @param document ce que porte ce numéro, dans le message de refus (« la box … : entrée »)
     * @param altered  message de refus d'un autre contenu sous le même numéro
     * @throws TrustException si le document est refusé
     */
    default void accept(UUID key, long serial, String payload, String document, String altered) {
        long highest = highest(key).orElse(0);
        if (serial < highest) {
            throw new TrustException("Retour en arrière refusé pour " + document + " n° " + serial + ", n° "
                    + highest + " déjà vu");
        }
        String digest = Digests.hex(payload);
        if (serial == highest && digest(key).filter(known -> !known.equals(digest)).isPresent()) {
            throw new TrustException(altered);
        }
        record(key, serial, digest);
    }

    /**
     * Mémoire des numéros des entrées d'une organisation partenaire, séparée de celle des box locales : un partenaire
     * qui publierait un numéro très élevé pour l'identifiant d'une box locale ne bloque pas ses entrées. Les clés sont
     * des UUID de version 3, qui ne coïncident jamais avec l'identifiant (aléatoire, version 4) d'une box.
     */
    default SerialMemory scoped(String partner) {
        SerialMemory base = this;
        Function<UUID, UUID> key = boxId -> UUID.nameUUIDFromBytes(("imagunity-partenaire:"
                + partner + ":" + boxId).getBytes(StandardCharsets.UTF_8));
        return new SerialMemory() {
            @Override
            public OptionalLong highest(UUID boxId) {
                return base.highest(key.apply(boxId));
            }

            @Override
            public Optional<String> digest(UUID boxId) {
                return base.digest(key.apply(boxId));
            }

            @Override
            public void record(UUID boxId, long serial) {
                base.record(key.apply(boxId), serial);
            }

            @Override
            public void record(UUID boxId, long serial, String digest) {
                base.record(key.apply(boxId), serial, digest);
            }
        };
    }

    /** Mémoire en mémoire vive (tests, outil du responsable). */
    static SerialMemory inMemory() {
        record Seen(long serial, String digest) {
        }
        Map<UUID, Seen> serials = new ConcurrentHashMap<>();
        return new SerialMemory() {
            @Override
            public OptionalLong highest(UUID boxId) {
                Seen seen = serials.get(boxId);
                return seen == null ? OptionalLong.empty() : OptionalLong.of(seen.serial());
            }

            @Override
            public Optional<String> digest(UUID boxId) {
                return Optional.ofNullable(serials.get(boxId)).map(Seen::digest);
            }

            @Override
            public void record(UUID boxId, long serial) {
                record(boxId, serial, null);
            }

            @Override
            public void record(UUID boxId, long serial, String digest) {
                serials.merge(boxId, new Seen(serial, digest), (old, now) -> now.serial() > old.serial()
                        || now.serial() == old.serial() && old.digest() == null ? now : old);
            }
        };
    }
}
