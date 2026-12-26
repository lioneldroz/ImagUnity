-- Logiciel de chaque box, d'après son compte rendu : version en marche, et dernière version écartée après un essai
-- manqué. Vides pour une box antérieure, qui ne les annonce pas.
ALTER TABLE configuration_report ADD COLUMN software_version VARCHAR(64);
ALTER TABLE configuration_report ADD COLUMN software_sequence BIGINT;
ALTER TABLE configuration_report ADD COLUMN rejected_version VARCHAR(64);
ALTER TABLE configuration_report ADD COLUMN rejected_sequence BIGINT;
