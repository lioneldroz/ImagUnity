/**
 * Réception des instances envoyées par les appareils de l'établissement.
 *
 * <p>{@link com.imagunity.dicom.input.DicomStoreScp} est le point d'entrée : port DICOM, cycle de vie, dépôts STOW-RS.
 * Chemin d'une instance :
 * <ol>
 *   <li>arrivée par C-STORE ({@link com.imagunity.dicom.input.StoreService}, après le contrôle de l'association par
 *       {@link com.imagunity.dicom.input.AccessControl}) ou par STOW-RS
 *       ({@link com.imagunity.dicom.input.Part10Intake}), écrite dans un fichier temporaire sous la surveillance de
 *       {@link com.imagunity.dicom.input.DiskGuard} ;</li>
 *   <li>contrôle, choix des partenaires et rangement ({@link com.imagunity.dicom.input.InstanceIntake},
 *       {@link com.imagunity.dicom.input.IncomingStore}) ;</li>
 *   <li>regroupement par étude ({@link com.imagunity.dicom.input.StudyAssembler}) ; une étude complète est confiée au
 *       {@link com.imagunity.dicom.input.StudyListener}.</li>
 * </ol>
 *
 * <p>L'écoute est locale ({@link com.imagunity.dicom.input.DicomInputConfig}) ; sources, AET et routes viennent de la
 * configuration centralisée ({@link com.imagunity.dicom.input.CentralInput}), appliquée sans redémarrage. Sans elle,
 * tout est refusé.
 */
package com.imagunity.dicom.input;
