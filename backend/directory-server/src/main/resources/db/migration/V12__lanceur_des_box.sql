-- Lanceur de chaque box, d'après son compte rendu (docs/reference/mise-a-jour-du-lanceur.md). Vides pour une box
-- antérieure, ou sous Docker, où le lanceur suit l'image.
ALTER TABLE configuration_report ADD COLUMN launcher_version VARCHAR(64);
ALTER TABLE configuration_report ADD COLUMN launcher_sequence BIGINT;
ALTER TABLE configuration_report ADD COLUMN launcher_rejected_version VARCHAR(64);
ALTER TABLE configuration_report ADD COLUMN launcher_rejected_sequence BIGINT;
ALTER TABLE configuration_report ADD COLUMN launcher_base INTEGER;
ALTER TABLE configuration_report ADD COLUMN server_read_at TIMESTAMP WITH TIME ZONE;
