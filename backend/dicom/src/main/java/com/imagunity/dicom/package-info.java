/**
 * Adaptateur DICOM de la box (dcm4che) : tout ce qui parle DICOM avec les appareils de l'établissement.
 *
 * <ul>
 *   <li>{@link com.imagunity.dicom.input} : <b>réception</b> par C-STORE et STOW-RS, routage et regroupement par
 *       étude ;</li>
 *   <li>{@link com.imagunity.dicom.web} : <b>DICOMweb</b>, la requête et la réponse HTTP de STOW-RS ;</li>
 *   <li>{@link com.imagunity.dicom.restore} : <b>restitution</b> aux PACS des études reçues des partenaires.</li>
 * </ul>
 *
 * <p>Ce paquet tient l'<b>essai de connexion</b> ({@link com.imagunity.dicom.DicomEcho}, C-ECHO vers un appareil) et
 * les outils communs aux trois autres : lecture bornée d'un fichier ({@link com.imagunity.dicom.DicomFiles}), client
 * DICOM ({@link com.imagunity.dicom.DicomScu}). {@code web} emploie {@code input} ; {@code input} et {@code restore}
 * s'ignorent.
 */
package com.imagunity.dicom;
