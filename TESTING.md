# Testing guide and coverage map

The test strategy uses fast unit/component tests for policy and input boundaries,
real PostgreSQL integration tests for locking and transactions, and a smaller set
of end-to-end checks for the complete deployed flow. This follows the direction of
[Google's testing pyramid](https://testing.googleblog.com/2015/04/just-say-no-to-more-end-to-end-tests.html).
There is no universal test count or coverage percentage that certifies production readiness.

## Run tests

From the project root:

```bash
./scripts/test.sh unit       # No running services required; database suites are explicitly skipped.
./scripts/db-start.sh        # Start the bundled local PostgreSQL instance if needed.
./scripts/test.sh all        # All Java tests, including real PostgreSQL and HTTP integration.
./scripts/start.sh           # Start the API, Worker and Mock ASR for end-to-end checks.
python3 scripts/verify.py    # HTTP scenarios, pagination, latency and a 120-chunk burst.
```

The test launcher uses the bundled Java/Maven toolchain and runs `clean verify`.
Database tests create random `test_*` schemas, apply the actual Flyway migrations,
and drop their own schemas afterward. They never truncate application tables.
`TEST_DATABASE=true` also enables them when invoking Maven directly.
Connection overrides: `TEST_DATABASE_URL` (base JDBC URL without query parameters),
`TEST_DATABASE_USER`, `TEST_DATABASE_PASSWORD`. Defaults target the bundled local database.
The two-worker test uses an ephemeral loopback HTTP port and a separate schema.
Its capacity of two is test-only; the running application's quota is unchanged.

Postman: import the two JSON files in `postman/`, select `Ambience · Local`, and run
all 27 requests in folder order, one iteration. Poll requests repeat automatically.
See `postman/README.txt` for variable configuration and scenario behavior.

## Coverage by layer

| Layer | Test file | Cases | Behaviors |
| --- | --- | ---: | --- |
| Configuration unit | `common/src/test/java/local/ambience/ApplicationSettingsTest.java` | 14 | Canonical defaults, inherited quota, invalid capacities, timeouts, retry/poll bounds, URL and API limits |
| Worker unit | `worker/src/test/java/local/ambience/DispatcherTest.java` | 15 | Full capacity, empty queue, rejected submission, 2xx/400/404/429/5xx policy, release, cancelled transport release, expired-task rejection, persistence failure, capped backoff |
| API MVC component | `backend/src/test/java/local/ambience/TranscriptionControllerTest.java` | 21 | Real MVC serialization/binding, exact input limits, null/blank/oversized input, malformed JSON, numeric ID precision, Location, 400/404, lookup of failed jobs, parameterized search |
| ASR HTTP-adapter component | `worker/src/test/java/local/ambience/AsrClientTest.java` | 12 | Official JSON contract, invalid payload rejection, URI escaping, UTF-8 response, HTTP error propagation, no extra mock-transport requests, timeout/disconnect/runtime cancellation before exception propagation |
| PostgreSQL integration | `common/src/test/java/local/ambience/TranscriptionDaoTest.java` | 13 | Atomic rollback, concurrent unique claims, ordered finalization, generation fencing, configurable attempts, shared quota/ownership/drain, hash partitions, UUID migration, numeric IDs, delayed retries, partial failure, duplicate outcomes, chunk recovery, slot expiry, stale release protection |
| Worker + PostgreSQL + real HTTP integration | `worker/src/test/java/local/ambience/WorkerIntegrationTest.java` | 1 | Two independent dispatchers, overlapping requests, shared quota, pending work retained in DB, real HTTP 500 retry, ordered aggregation and shutdown/drain |
| End-to-end | `scripts/verify.py` | Scenario-based | Normal response under 20s, URI preservation, failure/retry/throttle/disconnect, history filtering, nonoverlapping pagination, 120 chunks across five jobs, mock peak <= 100 |
| Presentation acceptance | `postman/Ambience.postman_collection.json` | 27 request definitions | Health, submit/poll, history, 404, retry/retry exhaustion, 429, disconnect, input validation, diagnostics |

Parameterized invocations count as separate cases: 76 Java cases total, consisting
of 29 unit, 33 component and 14 database/real-HTTP integration cases.
Unit and component tests have no database dependency. Database results are tested
against PostgreSQL rather than an in-memory database with different lock semantics.
Worker policy tests execute captured tasks/callbacks directly rather than waiting
for timers. Concurrency integration uses a response gate and bounded condition waits.
Expected error logs in negative tests are deliberate; inspect the test summary for failures.

## Reports and interpretation

`clean verify` generates JaCoCo HTML/XML/CSV reports in each module:

- `common/target/site/jacoco/index.html`
- `backend/target/site/jacoco/index.html`
- `worker/target/site/jacoco/index.html`

Surefire's per-case results are in each module's `target/surefire-reports/`.
Run `all` before quoting full coverage: a unit-only run intentionally excludes database suites.
The coverage numbers measure Java lines/branches executed by the module's JVM tests;
external Python and Postman runs are not included. Coverage is diagnostic evidence,
not proof of all possible interleavings, capacity or specification compliance.
The latest measured results are recorded in `test-results.txt`.

## Recorded load tests and assignment capacity assessment

These are historical measurements from **2026-11-30**, reviewed on 2026-12-01;
this documentation update did not rerun the benchmarks. The logs applied migrations
V1–V3, before numeric-job-ID, process-recovery and first-processing-time migrations and subsequent HTTP-contract changes.
They support the design choice, but are not a capacity certification of the final build.

### Workload derived from the assignment

The assignment supplies 1,000 daily active users, growing to 10,000, eight-hour
shifts, 30-minute visits with occasional 120-minute visits, approximately 140 spoken
words/minute, and 1 MB of audio/minute. Our modeling assumptions are: users are
clinicians recording throughout the shift, 10% of visits last 120 minutes, five-minute
chunks, 3× peak traffic, and independent 5% transient failures with at most three attempts.
The visit mix, peak multiplier and failure rate are assumptions, not measured demand.

| Quantity / formula | 1,000 DAU | 10,000 DAU |
| --- | ---: | ---: |
| Mean visit length = 0.9 × 30 + 0.1 × 120 | 39 min | 39 min |
| Recorded visits per clinician per shift = 480 / 39 | 12.31 | 12.31 |
| Mean chunks per visit = 39 / 5 | 7.8 | 7.8 |
| Average submissions/s = DAU × (480 / 39) / 28,800 | 0.427 | 4.274 |
| Peak submissions/s = average × 3 | 1.282 | 12.821 |
| Peak base chunks/s = peak submissions × 7.8 | 10 | 100 |
| Average ASR attempts/s = average submissions × 7.8 × (1 + 0.05 + 0.05²) | 3.508 | 35.083 |
| Peak ASR attempts/s = peak base chunks × 1.0525 | 10.525 | 105.25 |
| Mean in-flight calls at sustained peak = attempts/s × 7.5 s | 78.94 | 789.38 |
| Audio per shift = DAU × 480 min × 1 MB/min, decimal units | 480 GB | 4.8 TB |

Multiplying starts/second by seconds/call gives the average number of calls still
running at once. This is a steady-state estimate, not a maximum or latency guarantee.
A 30-minute visit has six chunks; a 120-minute visit has 24 chunks. Audio is represented
by URI in this service; the benchmark does not transfer these audio bytes. Its successful
transcript is 4,200 ASCII bytes/chunk, approximately 700 words at six bytes/word.

### Measurements: admission and database pool

Host: Apple M3, eight logical CPUs, 16 GiB RAM, local PostgreSQL 16.9 and Java 21.
This was not a resource-limited 2-vCPU / 2-GiB deployment.

**Admission microbenchmark:** actual slot reservation, transactional claim, executor
submission, concurrent outcome writes and releases; ASR returns immediately.
With 15,600 chunks, one admission thread achieved **3,850.54 dispatches/s**, mean
**0.260 ms**, P95 **0.298 ms**, P99 **0.328 ms**. Four threads achieved 5,543.74/s;
all chunks completed and slots were released. The single-thread result exceeds the
modeled 105.25 attempts/s, supporting simple single-thread admission on this host.
It excludes actual HTTP waits and the polling/recovery loop.
[Method](scripts/benchmark/README.txt) · [Raw results](scripts/benchmark/results.log).

**Pool workload:** real DAO transactions, the Worker's single-threaded polling loop,
retries, recovery sweep and concurrent virtual threads. ASR is simulated in-process
with 5–10-second waits and 5% failures. API and Worker have separate pools in one JVM;
unfinished jobs are polled every two seconds through the DAO. Peak runs offered
12.821 jobs/s for 120 seconds, including 30 seconds of warmup, then drained.

| Recorded metric | 100 slots, pool 8, 10k average | 1,000 slots, pool 8, 10k peak | 1,000 slots, pool 16, 10k peak |
| --- | ---: | ---: | ---: |
| Measured interval after warmup | 30.18 s | 90.47 s | 90.76 s |
| ASR attempt starts/s | 13.85 | 104.90 | 104.75 |
| Successful chunks/s | 12.89 | 100.10 | 100.10 |
| API / Worker connection acquisition timeouts | 0 / 0 | 0 / 0 | 0 / 0 |
| Sampled maximum active Worker DB connections | 1 | 4 | 13 |
| DAO job submission P95 | 6.583 ms | 4.831 ms | 6.722 ms |
| DAO job submission P99 | 10.052 ms | 8.423 ms | 38.045 ms |
| Queued chunks: end of warmup → end of measurement | 281 → 900 | 6 → 9 | 4 → 8 |
| Queued / processing after drain | Not drained | 0 / 0 | 0 / 0 |
| Final successful / failed chunks | Not drained | 12,040 / 2 | 12,065 / 1 |

The few terminal failures reflect injected failures exhausting the three-attempt
budget, not pool timeouts. No DAO submission errors were recorded. The peak runs
kept up with offered work without sustained queue growth. Eight connections per
pool were sufficient in this experiment; sixteen provided no throughput benefit.
These are single sequential runs, so tail-latency differences do not prove that
sixteen connections are inherently slower. Pool counts were sampled every 100 ms.
[Method and interpretation](scripts/benchmark/pool-load-notes.txt) ·
[Raw results](scripts/benchmark/pool-load-results.log).

### Does the current setup satisfy the assignment?

| Requirement / decision | Assessment supported by the evidence |
| --- | --- |
| Initial 1,000-DAU modeled traffic | The capacity calculation fits: 100 / 7.5 ≈ 13.33 attempts/s versus 10.525 peak attempts/s. This is modeling headroom, not a measured sustained latency guarantee. The HTTP burst test separately verified a peak concurrency of 100. |
| Single admission thread; DB pool size 8 | Supported for the historical local simulated 10k peak workload, including real transactions. There is no measured need for more scheduler threads or DB connections in that experiment. |
| 10,000 DAU with the current default 100 ASR slots | **Insufficient.** Even average demand is 35.083 attempts/s, above approximately 13.33/s capacity. The experiment directly observed queue growth from 281 to 900. More Workers alone cannot remove this provider limit. |
| 10,000 DAU after provider capacity expansion | **Conditionally supported for the DB/Worker path.** With 1,000 simulated slots, one Dispatcher and pool size 8 kept up with the modeled peak. Provider approval, aligned local/HTTP capacity, and final-build end-to-end validation are still required. The experiment did not change the live 100-slot quota. |
| Proposed 2-vCPU / 2-GiB API or Worker sizing | Not established: these runs used the M3 host without equivalent CPU/memory limits and did not record a resource-sizing profile. |
| Full assignment compliance | Not established solely by load tests. The bounded-reservation-lifetime assumption, provider assumptions and deployment validation limits below still apply. |

Before claiming the final deployment meets the 10k target, rerun the final build with
real HTTP ingress, polling and ASR networking on the intended resource limits and DB
network topology. Measure completion latency, queue age, CPU/heap/GC and DB pool waits
over a sustained run, including realistic retained history. Verify real-provider
capacity and the assumed cancellation contract. Large audio transfers/storage are a
separate test because this Worker passes URIs rather than downloading audio.

To reproduce the historical experiment types after building the current Worker JAR
and starting local PostgreSQL, run from the project root:

```bash
bash scripts/benchmark/run.sh       # Admission microbenchmark
bash scripts/benchmark/run.sh pool  # 100-slot baseline and 1,000-slot pool comparisons
```

Each benchmark uses an isolated temporary schema. Preserve new results separately
when comparing against these historical logs.

## Contract and load verification recorded on 2026-12-01

- `python3 scripts/verify_official_asr.py`: unmodified official starter at pinned commit
  `33528876365e6cdd0119f6de5381dfc699191d57`; known audio paths, ordered plain transcript,
  required status map, real missing-path 404 and permanent-500 retry exhaustion. Start the official service and switch
  the Worker ASR_URL as described in README before running.
- `python3 scripts/verify_latency.py --output latency-results.json`: real HTTP submissions
  at 1.282 jobs/s with 90% six-chunk and 10% 24-chunk visits; 160 jobs per scenario,
  5–10s fixture latency, 100 shared slots, one Worker, pool 8. Separate no-fault and
  deterministic approximately 5% per-attempt failure runs. Reports P50/P95/P99 by visit
  size, counts over 20s, maximum first-attempt queue wait and peak provider concurrency.
  Client polling every 0.5s is included in measured completion latency. This is a finite
  local run, not a production percentile guarantee or a 2-vCPU/2-GiB sizing test.
- Postman collection now checks the required map and uses `chunks` for attempt diagnostics.
- Latest measured results and report locations are recorded in `test-results.txt`.

Before the expiry simplification, the official-starter run passed: ordered plain transcript in **8.15s** with
one attempt per successful chunk, missing audio returned terminal 404, and the known
permanent-failure fixture exhausted exactly three attempts. See
[official ASR results](reports/official-asr-results.json). The earlier process-based crash run
completed all 120 chunks in **40.52s** after killing a Worker holding all 100 slots;
100 chunks retried, peak concurrency stayed at 100, and no manual slot update was used.
See [earlier process-recovery results](reports/recovery-process-results.json). The updated Postman/Newman run
passed **198 assertions**; the count varies with automatic polling iterations.

### Recorded HTTP latency before expiry simplification (2026-12-01)

One local Worker, one admission thread, global/local quota 100, DB pool 8; 160 jobs
per scenario (144 six-chunk visits and 16 24-chunk visits), offered at 1.282 jobs/s.
Each scenario offered work for approximately 124 seconds, then waited for completion.
The unthrottled arrival schedule does not wait for earlier jobs to finish.

| Scenario | Visit length / samples | P50 | P95 | P99 | Jobs >=20s | Max first-attempt queue wait |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| No faults | 30 min / 144 | 9.90s | 11.15s | 11.18s | 0 | 0.83s |
| No faults | 120 min / 16 | 10.21s | 11.20s | 11.20s | 0 | 0.89s |
| ~5% transient faults | 30 min / 144 | 10.15s | 18.26s | 20.29s | 2 | 0.82s |
| ~5% transient faults | 120 min / 16 | 15.74s | 26.95s | 26.95s | 2 | 0.83s |

All 320 jobs completed successfully. Happy path: **160/160 below 20 seconds**.
With transient faults, four jobs exceeded 20 seconds because retries add ASR waits;
that run is not presented as meeting a universal 20-second target. Provider peak
concurrency across the two runs was **99**, below the limit of 100. The no-fault run
made 1,248 attempts; the injected-fault run made 1,309. Percentiles include client
polling and startup; only 16 long visits per scenario means tail estimates are coarse.
These results support the modeled initial workload on this local host, not a guarantee
for arbitrary arrival bursts, another host, production ASR or an eight-hour shift.
[Per-job raw data](latency-results.json).

## Explicit limitations and separate tests

- The two-worker integration test uses two independent Dispatcher instances in one JVM.
  Actual process termination/restart is a separate destructive local test:
  `./scripts/verify-recovery.sh`. It stops/restarts local workers and uses the configured
  reservation lifetime to automatically reclaim orphan slots. It occupies all
  100 slots before SIGKILL and performs no manual release SQL. It is not part of `test.sh`.
- Explicit exercise assumption: HTTP request cancellation stops server-side ASR work.
  Adapter tests verify local cancellation before the exception escapes; Dispatcher tests
  verify immediate capacity release. They do not prove a real provider honors cancellation.
  Slot recovery now runs in Dispatcher on a one-second interval and clears reservations
  older than `slot-timeout-ms` (30s by default), without process registration or PID checks.
  This assumes all remote work ends within that lifetime measured from reservation,
  including scheduling/network delay; a local timeout or pre-send token check alone is
  not a proof. Unit/integration tests verify stale-token protection, fresh-slot retention,
  idempotent cleanup and rejection of expired executor work. A reservation whose DB commit
  acknowledgement was lost is also reclaimed by expiry, without needing the missing slot ID.
- `chunkStatuses` now follows the assignment map; `chunks` contains ordered diagnostics.
  Duplicate paths within one submission return 400. Official ASR success JSON is validated
  and only its transcript field is aggregated.
- The mock never downloads S3 objects or performs speech recognition. It cannot validate
  real audio transfer, provider latency distributions, authentication or S3 availability.
- The 120-chunk check is a concurrency burst, not a sustained 10k-DAU capacity proof.
  Existing load experiments and their assumptions are documented under `scripts/benchmark/`.
- No claim is made here about exhaustive crash windows, network partitions, long-duration
  soak tests, real speech-provider contract tests, or production infrastructure resilience.
  Official starter integration validates the supplied mock, not an external production ASR.

## Simplified expiry recovery verification

The final code removes WorkerRecovery and the worker_processes table via V7, replaces
node/PID configuration with one `slot-timeout-ms`, and uses the existing timer to clear
expired slots before sweeping chunks. No manual SQL, process registry or separate cron
service is needed. See `test-results.txt` for the latest test totals and rerun results.
The earlier latency/official-ASR records above remain historical; they are not claimed
as reruns of the expiry implementation.

Latest expiry implementation results: **76 Java cases passed**, HTTP happy path **10.61s**,
and all HTTP retry/error/history/burst scenarios passed. The full-quota SIGKILL run
recovered 100 abandoned reservations and completed all 120 chunks in **46.28s**, with
provider peak concurrency **100**, using only periodic expiry cleanup.
[Current recovery result](reports/recovery-results.json) · [Current HTTP result](reports/http-results.json).
