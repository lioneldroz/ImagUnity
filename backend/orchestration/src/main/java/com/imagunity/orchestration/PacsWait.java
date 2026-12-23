package com.imagunity.orchestration;

import java.time.Instant;

/**
 * Attente d'un transfert reçu dont le PACS est injoignable.
 *
 * @param pacs  PACS attendu : {@code AET@adresse:port/AET de la box}
 * @param since premier essai manqué
 * @param until le transfert échouera si le PACS n'a pas répondu d'ici là
 */
public record PacsWait(String pacs, Instant since, Instant until) {
}
