# Asynchronous transcription service

Java 21 / Spring Boot / PostgreSQL implementation of the [Ambience take-home](https://ambiencehealthcare.notion.site/Backend-Transcription-Take-Home-3599427b6cf580a5984ade431c1da533).
Submit ordered audio URIs, receive a job ID immediately after the transaction commits,
and poll for an ordered transcript. Authentication and audio splitting are out of scope.

See the [presentation PDF](docs/Presentation.pdf) for estimates, architecture diagrams,
design tradeoffs and the scaling plan (exported from Lark on December 1, 2026).

## Architecture

```mermaid
flowchart LR
  Client -->|POST /transcribe| API
  API -->|transaction: job + ordered chunks| DB[(PostgreSQL)]
  Client -->|GET progress / history| API
  DB -->|claim one due chunk; shared slot| Worker
  Worker -->|parallel virtual threads| ASR[ASR HTTP service]
  Worker -->|short result transaction; release slot| DB
```

PostgreSQL is the durable queue. One admission thread per Worker reserves capacity,
claims one due chunk with `FOR UPDATE SKIP LOCKED`, and submits a virtual-thread task.
There is no JDBC connection held while waiting for ASR. Slots enforce a global limit
across Workers; a local semaphore bounds each process. A unique token per reservation
prevents a late completion from clearing a newer reservation.

Results lock the parent job before updating a chunk. Attempt generations fence stale
results; all terminal chunks finalize the job once. Text is concatenated in input order.
A failed job retains successful chunks' partial text; `completedTime` marks finalization.
HTTP 429/5xx and transport failures retry up to three total attempts. Other HTTP errors
are terminal. Backoff is bounded with jitter; 429 also pauses local admission.

## Run on the provided Apple Silicon setup

```bash
./scripts/bootstrap.sh       # First checkout: download local tools and build
./scripts/start.sh           # PostgreSQL, deterministic ASR fixture, API and Worker
./scripts/stop.sh            # Graceful stop; preserves database
./scripts/build.sh           # Rebuild after code changes, then restart
```

Tools live in `.tools/`, data/logs in `.run/`; neither should be committed.
API: `http://127.0.0.1:8080`; Worker diagnostics: `http://127.0.0.1:8081/internal/capacity`;
fixture: `http://127.0.0.1:8090`; bundled PostgreSQL: `localhost:55432`.
The fixture uses the official `{path, transcript}` success response, but supports
controlled failures for reproducible tests. It does not recognize speech or download S3 audio.

## Run with your own tools (Linux, macOS, or Windows shell equivalent)

Prerequisites: Java 21, Maven 3.9+, PostgreSQL 16+, Python 3 for optional test scripts,
and Node.js 18+ for the official ASR starter. Create a database and user allowed to
create tables; Flyway applies migrations automatically. From the project root:

```bash
export DB_URL='jdbc:postgresql://127.0.0.1:5432/ambience'
export DB_USER='ambience'
export DB_PASSWORD='your-local-password'
mvn clean package -DskipTests
# Terminal 1
java -jar backend/target/backend-1.0.0.jar
# Terminal 2: launch the bundled fixture, or the official starter below
python3 scripts/mock_asr.py
# Terminal 3
java -jar worker/target/worker-1.0.0.jar
```

Use the same DB settings in each terminal. For another local Worker, use
`java -jar worker/target/worker-1.0.0.jar --server.port=8082` from the same project root.
All Workers use the same database and expiry policy. The bundled launcher also
supports `worker.instances`; no process-registration table is required.

## Official ASR integration

The assignment supplies [this starter](https://github.com/schwers/asr-sample-service).
It returns JSON, not plain text. `AsrClient` validates the matching `path` and extracts
only the string `transcript`; malformed success responses fail and retry within budget.

```bash
git clone https://github.com/schwers/asr-sample-service.git .tools/asr-sample-service
cd .tools/asr-sample-service
git checkout 33528876365e6cdd0119f6de5381dfc699191d57
npm ci
npm start                   # Official service: localhost:3000
```

Then restart the Worker with `ASR_URL=http://localhost:3000` (retain the same DB settings).
The official service recognizes fixed paths such as `audio-file-1.wav`; demo S3 URIs
are not present in its fixture map and correctly return 404. Run
`python3 scripts/verify_official_asr.py` against the API after switching the Worker.
Switch back to the bundled fixture before Postman or deterministic scenario tests.

## API contract

```bash
curl -i -X POST http://127.0.0.1:8080/transcribe \
  -H 'Content-Type: application/json' \
  -d '{"userId":"alex","audioChunkPaths":["audio-file-1.wav","audio-file-2.wav"]}'
# HTTP 202; {"jobId":"73"}; Location: /transcript/73
curl http://127.0.0.1:8080/transcript/73
curl 'http://127.0.0.1:8080/transcript/search?userId=alex&jobStatus=completed&limit=50&offset=0'
```

```json
{
  "jobId": "73",
  "userId": "alex",
  "jobStatus": "completed",
  "transcriptText": "first transcript\nsecond transcript",
  "chunkStatuses": {"audio-file-1.wav": "completed", "audio-file-2.wav": "completed"},
  "completedTime": "2026-12-01T20:00:00Z",
  "chunks": [
    {"chunkIndex": 0, "audioPath": "audio-file-1.wav", "status": "completed", "attemptCount": 1},
    {"chunkIndex": 1, "audioPath": "audio-file-2.wav", "status": "completed", "attemptCount": 1}
  ]
}
```

`chunkStatuses` follows the required audio-path-to-status map. `chunks` adds ordered
diagnostics (including errors and first-processing timestamps). Duplicate paths within
one submission return 400 to avoid ambiguous map keys; separate jobs may reuse paths.
`transcriptText` and `completedTime` are null until terminal. Unknown IDs return 404;
invalid input/filter/pagination returns 400. Numeric BIGINT IDs are exposed as decimal
strings to preserve JavaScript precision. Search filters are independently optional,
all retained history is searchable, and results are paginated newest first. Offset
pagination is not a fixed snapshot while new jobs arrive.

## Configuration and recovery

All editable defaults are in **`config/ambience.properties`**, packaged as a fallback
resource and bound to validated immutable settings. Restart after changing configuration.
Defaults: one Worker, one admission thread, 100 global/local ASR permits, eight JDBC
connections per API/Worker pool, three attempts, 15s HTTP response timeout, 30s task
recovery timeout. The HTTP pool scales with the local quota. No hidden HTTP retries.

**Explicit provider assumption:** cancelling an HTTP request stops its remote ASR
work before normal capacity is reused. This is an exercise assumption, not an HTTP
guarantee or a claim proven for an arbitrary provider. A provider without reliable
cancellation needs confirmed completion or a verified remote execution bound before
reuse; a local timeout alone is insufficient.

Recovery is one periodic task in `Dispatcher` (default: every second):

1. Clear slots whose `reserved_at` is older than `slot-timeout-ms` (default: 30 seconds).
2. Recover chunks whose processing timeout has elapsed: retry if budget remains, otherwise fail.

There is no `worker_processes` table, PID check, heartbeat, node-identity file or separate
cron deployment. Every Worker can run the same idempotent cleanup. If all Workers stop,
the first restarted Worker resumes cleanup. Slots left by a crash, a failed release or
an uncertain reservation commit all expire through the same path.

**Bounded-lifetime assumption:** all remote work for a reservation must end within its
configured lifetime measured from database `reserved_at`, including dispatch/network
and executor delay. The sample ASR's usual 5–10s latency alone does not prove this
stronger contract. The exercise explicitly assumes it. An executor task checks that
its token is still current before sending; this rejects already-expired work but is
not distributed fencing against a pause immediately after that check. A real provider
must enforce the deadline/bound before this policy can guarantee its concurrency cap.

Normal completion still releases immediately. A late release matches both slot ID and
token, so it cannot free a newer reservation. Cleanup does not return local permits:
only the original task returns its own permit once. All Workers must use identical
expiry and quota settings. Stop old Workers before applying V7, which removes the old
process table; historical V5 is retained so applied Flyway migrations remain valid.
Stop admission and drain before changing quota; a higher quota needs provider approval.

## Testing and capacity evidence

See [TESTING.md](TESTING.md) for test layers, exact commands, historical benchmarks,
and limitations, and [test-results.txt](test-results.txt) for recorded results.

```bash
./scripts/test.sh unit
./scripts/db-start.sh
./scripts/test.sh all
python3 scripts/verify.py
./scripts/verify-recovery.sh  # Destructive to local demo Workers; no external ASR
python3 scripts/verify_latency.py --output latency-results.json
```

Postman: import the collection and environment in `postman/`, then run folders in order.
[Postman instructions](postman/README.txt). Recovery and load tests create identifiable
test jobs; use an isolated database if existing demo history must remain pristine.

Historical M3 tests support single-thread admission and eight connections per pool at
simulated 10k-DAU peak **with 1,000 ASR slots**. Current 100-slot capacity cannot sustain
the modeled 10k average. Scaling first requires more provider capacity (~790 mean
in-flight at peak, plus headroom), then measurement of queue age, completion latency,
CPU/heap/GC and DB waits to decide whether to add Workers or eventually MQ.
These measurements do not certify a 2-vCPU/2-GiB deployment or real audio networking.

## Code navigation and remaining tradeoffs

- `TranscriptionController`: validation and public API; search currently builds parameterized SQL.
- `TranscriptionDao`: transactional creation/claims, attempt fencing, aggregation and snapshots.
- `AsrCapacityDao`: durable global reservations; the shared capacity-row lock serializes admission.
- `Dispatcher`: local admission, parallel calls, retry decisions and capacity release.
- `AsrClient`: one pooled HTTP call, official JSON parsing and request cancellation.
- `WorkerConfiguration`: Apache HTTP pool, virtual-thread executor and recovery scheduler.

PostgreSQL avoids another broker and keeps submission transactional. Costs are polling,
coordination writes and a shared admission lock. Search has per-job reads and offset
pagination; optimize with batch reads/cursors if retained history makes it slow.
Database/provider outages, distributed fencing, long soak runs and production resource
sizing remain separate validation work. Authentication is explicitly out of scope.
