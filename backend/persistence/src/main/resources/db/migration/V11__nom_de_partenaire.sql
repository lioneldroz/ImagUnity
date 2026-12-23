-- Nom annoncé par le partenaire : l'annuaire admet 256 caractères, que H2 peut compter double (UTF-16). La colonne de V2
-- (255) était trop courte : l'enregistrement du partenaire, donc l'appairage, échouait.
ALTER TABLE peer ALTER COLUMN display_name SET DATA TYPE VARCHAR(512);
