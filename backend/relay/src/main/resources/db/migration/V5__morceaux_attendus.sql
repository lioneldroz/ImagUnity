-- Morceaux annoncés et pas encore reçus : leur place est réservée à chaque création, et la purge oublie les plus anciens.
CREATE INDEX idx_chunk_awaited ON chunk (uploaded, created_at);
