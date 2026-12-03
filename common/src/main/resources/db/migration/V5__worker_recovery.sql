-- Process start time disambiguates PID reuse. Only a supervisor on the same node
-- may prove that a registered process has exited; a missed heartbeat is not proof.
CREATE TABLE worker_processes (
 owner text PRIMARY KEY,
 node_id text NOT NULL,
 pid bigint NOT NULL,
 process_started_at text NOT NULL,
 death_observed_at timestamptz
);
CREATE INDEX worker_processes_node_idx ON worker_processes(node_id);
