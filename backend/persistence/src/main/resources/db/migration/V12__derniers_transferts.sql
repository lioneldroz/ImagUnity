-- Derniers transferts envoyés et reçus, relus sans cesse par la console : sans index, la table entière était triée à
-- chaque lecture, de plus en plus longue avec les mois.
CREATE INDEX idx_transfer_recent ON transfer (updated_at DESC, created_at DESC);
CREATE INDEX idx_inbound_transfer_recent ON inbound_transfer (updated_at DESC, created_at DESC);
