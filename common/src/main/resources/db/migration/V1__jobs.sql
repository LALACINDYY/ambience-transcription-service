CREATE TABLE jobs (
 id uuid PRIMARY KEY, user_id text NOT NULL, status text NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','processing','completed','failed')),
 created_at timestamptz NOT NULL DEFAULT now(), completed_time timestamptz, transcript_text text);
CREATE TABLE job_chunks (
 job_id uuid NOT NULL REFERENCES jobs(id), chunk_index int NOT NULL CHECK(chunk_index>=0), audio_uri text NOT NULL,
 status text NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','processing','retry_wait','completed','failed')),
 attempt_count int NOT NULL DEFAULT 0 CHECK(attempt_count BETWEEN 0 AND 3), next_attempt_at timestamptz NOT NULL DEFAULT now(),
 processing_started_at timestamptz, transcript_text text, error text, PRIMARY KEY(job_id,chunk_index));
CREATE INDEX jobs_history_idx ON jobs(created_at DESC,id DESC);
CREATE INDEX jobs_user_history_idx ON jobs(user_id,created_at DESC,id DESC);
CREATE INDEX jobs_status_history_idx ON jobs(status,created_at DESC,id DESC);
CREATE INDEX chunks_ready_idx ON job_chunks(next_attempt_at,job_id,chunk_index) WHERE status IN ('pending','retry_wait');
CREATE INDEX chunks_processing_timeout_idx ON job_chunks(processing_started_at,job_id,chunk_index) WHERE status='processing';
-- Durable slot state survives worker crashes. A slot is reserved BEFORE any remote call.
CREATE TABLE asr_slots (slot_id int PRIMARY KEY CHECK(slot_id BETWEEN 1 AND 100), owner text, reserved_at timestamptz);
INSERT INTO asr_slots(slot_id) SELECT generate_series(1,100);
