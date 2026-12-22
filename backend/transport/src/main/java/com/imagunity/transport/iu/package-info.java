/**
 * Adaptateur IU-T du port de transport : {@link com.imagunity.transport.iu.IuTransport} assemble les rôles de la box
 * (files de réception, messages reçus, boîte d'envoi, fichiers envoyés et reçus, état sur disque).
 *
 * <p>Il s'appuie sur deux protocoles, {@code file} (IU-FILE) et {@code message} (IU-MSG), indépendants l'un de l'autre,
 * eux-mêmes posés sur {@code relay} (accès HTTP au relais). Aucun de ces sous-paquets ne doit dépendre de celui-ci.
 * {@code tool} est l'outil d'essai, hors de la box.
 */
package com.imagunity.transport.iu;
