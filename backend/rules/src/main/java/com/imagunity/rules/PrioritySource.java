package com.imagunity.rules;

import java.time.Instant;

/** Règles de priorité en vigueur, pour la console (lecture seule). */
public interface PrioritySource {

    /**
     * État des règles.
     *
     * @param rules    règles en vigueur
     * @param source   provenance : « configuration centrale n° 3 » ou « aucune règle centrale »
     * @param loadedAt chargement des règles en vigueur
     * @param error    dernier refus d'une configuration centrale invalide, ou {@code null}
     */
    record Snapshot(PriorityRules rules, String source, Instant loadedAt, String error) {
    }

    Snapshot snapshot();
}
