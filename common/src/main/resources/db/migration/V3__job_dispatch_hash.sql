-- Stable across Java processes and database restarts; independent of PostgreSQL hash functions.
-- The first unsigned 32 bits of MD5(job_id text) determine the admission thread.
ALTER TABLE job_chunks ADD COLUMN dispatch_hash bigint
  GENERATED ALWAYS AS (
    ('x' || substr(md5(job_id::text), 1, 8))::bit(32)::bigint
  ) STORED;
-- Existing ready-work index remains useful for time ordering; modulo is a residual filter.
