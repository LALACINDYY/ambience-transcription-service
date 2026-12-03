-- Replace process registration with time-based reservation recovery.
-- Deploy after stopping old Workers; historical migrations remain immutable.
DROP TABLE worker_processes;
CREATE INDEX asr_slots_expiry_idx ON asr_slots(reserved_at) WHERE owner IS NOT NULL;
