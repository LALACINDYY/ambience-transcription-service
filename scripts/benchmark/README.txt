Dispatch admission benchmark

Run from the project directory after building the Worker and starting local PostgreSQL:
  bash scripts/benchmark/run.sh

The runner loads the currently packaged worker/target/worker-1.0.0.jar.
Rebuild that JAR first when comparing implementation changes.

Measurement:
- Calls the actual private Dispatcher.dispatchOne method via reflection.
- Includes local permit admission, shared slot reservation, transactional chunk claim,
  parent job status update and submission to the actual virtual-thread executor.
- Replaces only AsrClient.transcribe with immediate success; no HTTP or audio transfer.
- Actual asynchronous outcome writes and slot releases compete for the same DB pool.
- Measures successful dispatch calls, including any permit wait, and total admission
  wall time. Final completion drain and data setup are outside that wall time.
- Does not run the polling/backoff loop or periodic recovery sweep.
- Uses Hikari's 8-connection pool, 100 local/global permits in an isolated schema.
- Each workload contains 90% six-chunk jobs and 10% twenty-four-chunk jobs.
- Warms up both configurations; alternates 1/4-thread order over three small rounds.
- Verifies every chunk completed exactly once, all jobs completed and no slots remain.
- Drops the random schema in finally; never modifies the application's public data.

Observed environment: Apple M3, 8 logical CPUs, 16 GiB RAM, local PostgreSQL 16.9,
Java 21. PostgreSQL fsync, full_page_writes and synchronous_commit were on.
Raw output: results.log.

Results (milliseconds per successful dispatch):
Workload              Threads  Throughput/sec  Mean       P95        P99
3,900 chunks, round 1     1       3434.63        0.291      0.406      0.532
3,900 chunks, round 2     1       3397.64        0.294      0.379      0.801
3,900 chunks, round 3     1       4004.72        0.250      0.285      0.322
3,900 chunks, round 1     4       5272.93        0.730      1.118      1.576
3,900 chunks, round 2     4       5623.95        0.634      0.922      1.283
3,900 chunks, round 3     4       6703.29        0.582      0.809      1.000
15,600 chunks            1       3850.54        0.260      0.298      0.328
15,600 chunks            4       5543.74        0.703      1.047      2.012

Interpretation:
One admission thread has ample headroom versus the modeled 105.25 attempts/sec
on this local workload. This does not establish production capacity or end-to-end
latency. Remote DB round trips, large retained history, concurrent API traffic,
real transcript payloads, recovery scans, failures and actual ASR occupancy are
not modeled. Fresh-schema tests fit largely in cache. Four-thread timings include
contention; aggregate throughput is not simply one divided by per-call latency.
The running application's thread count and provider quota were not changed.
