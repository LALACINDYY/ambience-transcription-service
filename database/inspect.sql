-- Connection: Ambience Local / PostgreSQL / 127.0.0.1:55432 / postgres / ambience
-- Recent transcription jobs.
SELECT id, user_id, status, created_at, completed_time, transcript_text
FROM public.jobs
ORDER BY created_at DESC
LIMIT 100;

-- Recent jobs and their ordered audio chunks.
SELECT c.job_id, c.chunk_index, c.audio_uri, c.status, c.attempt_count,
       c.next_attempt_at, c.processing_started_at, c.error, c.transcript_text
FROM public.job_chunks c
JOIN public.jobs j ON j.id = c.job_id
ORDER BY j.created_at DESC, c.job_id, c.chunk_index
LIMIT 200;

-- Shared ASR limit and occupied slots.
SELECT * FROM public.asr_capacity;
SELECT slot_id, owner, reserved_at
FROM public.asr_slots
ORDER BY slot_id;
