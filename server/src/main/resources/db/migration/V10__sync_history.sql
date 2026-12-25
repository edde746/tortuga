-- Which history of the accounts' records this database holds: one random id, reported with every pull
-- (PullResponse.historyId in shared). A restore from a backup replaces it (backup/tortuga-backup.sh), so a device that
-- comes back after the counters have passed its cursor again still learns that writes it saw are gone. A backup from
-- before this table gets a new id when this migration runs on it.
CREATE TABLE sync_history (
    id         boolean PRIMARY KEY DEFAULT true CHECK (id),
    history_id uuid NOT NULL DEFAULT gen_random_uuid()
);
INSERT INTO sync_history DEFAULT VALUES;
