/**
 * Adaptateur DICOM de la box (dcm4che) : tout ce qui parle DICOM avec les appareils de l'établissement.
 *
 * <ul>
 *   <li><b>Réception</b> : {@link com.imagunity.dicom.DicomStoreScp} (C-STORE et C-ECHO, contrôle des émetteurs et
 *       des destinations) et {@link com.imagunity.dicom.StowService} (STOW-RS, DICOMweb, dont les instances sont
 *       reçues par {@link com.imagunity.dicom.Part10Intake}). Chaque instance reçue est
 *       contrôlée, routée vers un ou plusieurs partenaires et rangée par {@link com.imagunity.dicom.InstanceIntake},
 *       puis regroupée par étude ({@link com.imagunity.dicom.StudyAssembler}) ; les études complètes sont confiées au
 *       {@link com.imagunity.dicom.StudyListener}.</li>
 *   <li><b>Configuration</b> : écoute et réception locales ({@link com.imagunity.dicom.DicomInputConfig}) ; sources,
 *       AET et routes par la configuration centralisée ({@link com.imagunity.dicom.CentralInput}), appliquée sans
 *       redémarrage. Sans elle, l'entrée refuse tout.</li>
 *   <li><b>Restitution</b> : {@link com.imagunity.dicom.DicomRestorer} renvoie aux PACS désignés par les routes
 *       entrantes de la configuration centralisée les études reçues des partenaires (C-STORE).</li>
 *   <li><b>Essai de connexion</b> : {@link com.imagunity.dicom.DicomEcho} (C-ECHO vers un appareil).</li>
 * </ul>
 */
package com.imagunity.dicom;
