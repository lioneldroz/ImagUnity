package com.imagunity.dicom.input;

/**
 * Circonstances de l'arrivée d'une instance.
 *
 * @param central       entrée DICOM de la configuration centralisée, lue pour cette instance
 * @param source        émetteur, pour le routage, les journaux et le suivi
 * @param calledAet     destination DICOM visée
 * @param expectedStudy étude imposée (STOW-RS), ou {@code null}
 */
record Deposit(CentralInput central, String source, String calledAet, String expectedStudy) {
}
