-- Purge quotidienne de l'historique : sans index, la table entière des paquets reçus serait lue à chaque lot. Il sert
-- aussi à retrouver, toutes les heures, les paquets encore sur le disque.
CREATE INDEX idx_inbound_file_state ON inbound_file (state, updated_at);
