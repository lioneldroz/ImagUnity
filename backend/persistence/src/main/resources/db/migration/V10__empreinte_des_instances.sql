-- Empreinte (SHA-256 du fichier DICOM) de chaque instance empaquetée : une instance renvoyée par le PACS pendant le
-- transfert ne repart que si son contenu a changé. Vide pour les transferts antérieurs : contenu inconnu.
ALTER TABLE transfer_instance ADD COLUMN sha256 VARCHAR(64);
