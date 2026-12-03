Postman local acceptance tests

1. Run ./scripts/start.sh from the ambience directory.
2. Import Ambience.postman_collection.json and Local.postman_environment.json.
3. Select the Ambience · Local environment.
4. Run the collection in its default order with Iterations = 1.
5. History tests depend on the success scenario. Other scenario folders can run independently.

For manual testing, Send Submit first, then Send Poll. The job ID is saved automatically.
Runner repeats polling every second, up to 60 checks; manual Send does not loop.
Collection Variables contains generated job IDs, paths and scenario users.
Submit > Scripts > Pre-request sets the user and creates unique visit paths on every run.
Change the user in that script to keep submission and history filters consistent.
Environment variables override collection variables with the same name.

Normal ASR requests take 5–10 seconds. /fast/ error scenarios take 0.1 seconds per call.
The mock recognizes exact path segments: missing (404), fail (500), retry (500 twice),
throttle (429 once), disconnect (connection closed), and ok (success).
S3-style URIs are synthetic; the mock never connects to S3 or downloads audio.
ASR 404/500/429 responses do not change submission HTTP 202 or lookup HTTP 200.
The disconnect case cancels the failed HTTP request and returns capacity immediately.
Assumption: HTTP cancellation stops server-side ASR work; this is not a generic HTTP guarantee.

27 request definitions assert HTTP status, IDs, terminal outcomes, attempt counts,
transcript ordering and completion timestamps. Repeated polls add assertions at runtime.
newman-results.json and newman-output.txt contain the latest actual CLI execution results.
See TESTING.md in the project root for unit, component and database integration coverage.

chunkStatuses is the required audio-path-to-status map. Ordered diagnostics are in chunks.
Re-import the updated collection after the API contract change. Duplicate paths in one job return 400.
