package com.imagunity.relay.queues;

import com.imagunity.directory.LocalDirectory;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Identifiants de dépôt réservés par les box : chacune publie les adresses de ses files dans son entrée d'annuaire,
 * signée par le responsable. Aucune autre box ne peut donc se les approprier.
 */
public final class ReservedQueues {

    /** Clés d'adresse IU-T d'une entrée d'annuaire : {@code iu}, {@code iu-2}… (une par relais de la box). */
    private static final Pattern IU_ADDRESS = Pattern.compile("iu(?:-([2-9]|[1-9][0-9]))?");
    private static final Pattern PUBLISHED = Pattern.compile(".*/iu/v1/queues/([A-Za-z0-9_-]{43})");

    private final LocalDirectory directory;

    public ReservedQueues(LocalDirectory directory) {
        this.directory = directory;
    }

    /** Vrai si l'entrée de cette box publie une adresse portant cet identifiant de dépôt. */
    boolean published(UUID boxId, String sendId) {
        return directory.entry(boxId).stream().flatMap(entry -> entry.transport().entrySet().stream())
                .filter(address -> address.getValue() != null && IU_ADDRESS.matcher(address.getKey()).matches())
                .map(Map.Entry::getValue).map(PUBLISHED::matcher).filter(Matcher::matches)
                .anyMatch(address -> sendId.equals(address.group(1)));
    }
}
