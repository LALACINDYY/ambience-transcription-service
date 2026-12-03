-- Replace UUID job keys with database-generated BIGINT identities while retaining all job data.
-- Stop old API/Worker processes before applying this incompatible key-type migration.
ALTER TABLE jobs ADD COLUMN numeric_id bigint GENERATED ALWAYS AS IDENTITY;
ALTER TABLE job_chunks ADD COLUMN numeric_job_id bigint;
UPDATE job_chunks c SET numeric_job_id=j.numeric_id FROM jobs j WHERE c.job_id=j.id;

ALTER TABLE job_chunks DROP CONSTRAINT job_chunks_job_id_fkey;
ALTER TABLE job_chunks DROP CONSTRAINT job_chunks_pkey;
ALTER TABLE job_chunks DROP COLUMN dispatch_hash;
ALTER TABLE job_chunks DROP COLUMN job_id;
ALTER TABLE jobs DROP CONSTRAINT jobs_pkey;
ALTER TABLE jobs DROP COLUMN id;

ALTER TABLE jobs RENAME COLUMN numeric_id TO id;
ALTER TABLE jobs ADD PRIMARY KEY (id);
ALTER TABLE job_chunks RENAME COLUMN numeric_job_id TO job_id;
ALTER TABLE job_chunks ALTER COLUMN job_id SET NOT NULL;
ALTER TABLE job_chunks ADD PRIMARY KEY (job_id,chunk_index);
ALTER TABLE job_chunks ADD FOREIGN KEY (job_id) REFERENCES jobs(id);
ALTER TABLE job_chunks ADD COLUMN dispatch_hash bigint
  GENERATED ALWAYS AS (('x' || substr(md5(job_id::text),1,8))::bit(32)::bigint) STORED;

-- Dropping the old key columns also removes indexes that reference them.
CREATE INDEX jobs_history_idx ON jobs(created_at DESC,id DESC);
CREATE INDEX jobs_user_history_idx ON jobs(user_id,created_at DESC,id DESC);
CREATE INDEX jobs_status_history_idx ON jobs(status,created_at DESC,id DESC);
CREATE INDEX chunks_ready_idx ON job_chunks(next_attempt_at,job_id,chunk_index)
  WHERE status IN ('pending','retry_wait');
