/**
 * Empaquetage d'une étude.
 *
 * <p>{@link com.imagunity.packaging.StudyPackager} produit un ou plusieurs paquets {@code .tar.zst} (instances DICOM
 * octet pour octet, compression zstd sans perte, manifeste avec une empreinte SHA-256 par instance), découpés de
 * préférence entre deux séries au-delà d'une taille et d'un nombre d'instances.
 * {@link com.imagunity.packaging.PackageReader} les dépaquette et vérifie leur intégrité ; un paquet reçu est traité
 * comme une donnée non fiable.
 */
package com.imagunity.packaging;
