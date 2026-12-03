-- Preserve all occupied slots and existing attempt generations during upgrade.
ALTER TABLE asr_slots DROP CONSTRAINT asr_slots_slot_id_check;
ALTER TABLE asr_slots ADD CONSTRAINT asr_slots_slot_id_check CHECK (slot_id > 0);
ALTER TABLE job_chunks DROP CONSTRAINT job_chunks_attempt_count_check;
ALTER TABLE job_chunks ADD CONSTRAINT job_chunks_attempt_count_check CHECK (attempt_count >= 0);
-- Database is the authoritative concurrency limit shared by all worker processes.
CREATE TABLE asr_capacity (
  id int PRIMARY KEY CHECK (id = 1),
  max_concurrency int NOT NULL CHECK (max_concurrency > 0)
);
